package com.karga.android.ui.karga.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.kit.KargaCanvas
import com.karga.android.ui.karga.kit.KargaDialog
import com.karga.android.ui.karga.kit.rememberKargaMetrics

/**
 * Copy for the approval flow (Figma F11.01–F11.05). Quoted strings are verbatim from the frames.
 * The session and rejection answers are not drawn in Figma; see the design requests before changing them.
 */
internal object KargaApprovalCopy {
    const val TITLE = "Approval needed"
    const val RUN = "Run"
    const val REJECT = "Reject"
    const val MORE = "More approval options"
    const val COPY = "Copy"
    const val BASH = "bash"
    const val WAITING = "Waiting for approval"
    const val RUNNING = "Running command"
    const val RAN = "Ran command"
    const val ALLOW_SESSION = "Allow this session"
    const val ALLOW_SESSION_DETAIL = "Don't ask again for this command until the chat ends."
    const val ALWAYS = "Always allow…"
    const val ALWAYS_DETAIL = "Adds a permanent pattern to the allowlist on studio."
    const val REJECT_WITH_REASON = "Reject with a reason"
    const val REJECT_WITH_REASON_DETAIL = "Hermes sees your reason and can try another way."
    const val ALWAYS_TITLE = "Always allow this command?"
    const val ALWAYS_CONFIRM = "Always allow"
    const val CANCEL = "Cancel"
    const val ALLOWED_SESSION = "Allowed this session"
    const val REJECTED = "Rejected"

    /** F11.03 body. The command is quoted and the host named, exactly as drawn. */
    fun alwaysBody(command: String, host: String): String =
        "This adds the “$command” pattern to your permanent allowlist on $host. " +
            "Hermes won't ask again for commands like this — in this chat or any future one."

    fun alwaysSaved(host: String): String = "Always allowed · saved on $host"
}

/** How the user answered an approval. Only [Always] has drawn copy; the other answers are decisions to confirm. */
enum class KargaApprovalScope { Once, Session, Always }

/** The state of one approval card (F11.01 pending, then resolved by the user's answer). */
sealed interface KargaApprovalState {
    data object Pending : KargaApprovalState
    data class Allowed(val scope: KargaApprovalScope, val host: String) : KargaApprovalState
    data object Rejected : KargaApprovalState
}

/** The line that names the answer once the card has resolved. Null while the card is pending. */
fun KargaApprovalState.resolvedLine(): String? = when (this) {
    KargaApprovalState.Pending -> null
    is KargaApprovalState.Allowed -> when (scope) {
        KargaApprovalScope.Always -> KargaApprovalCopy.alwaysSaved(host)
        KargaApprovalScope.Session -> KargaApprovalCopy.ALLOWED_SESSION
        // DG6 §18: once shows no persistent answer line; the tool row carries Running
        KargaApprovalScope.Once -> null
    }
    KargaApprovalState.Rejected -> KargaApprovalCopy.REJECTED
}

/**
 * The inline approval card (Figma `Approval card`, F11.01). Pending shows the reason, the command, and Run,
 * Reject and More: Run and Reject split the card on a phone, as drawn; on a wide window they keep the width of
 * their labels at the end of the card, the primary last (K72). Resolved shows the answer above the command, with no
 * actions.
 */
@Composable
fun KargaApprovalCard(
    command: String,
    reason: String,
    state: KargaApprovalState,
    onCopy: () -> Unit,
    onRun: () -> Unit,
    onReject: () -> Unit,
    onMore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // K72: the frame's half-width pair is for a phone; a wide window sizes Run and Reject to their content
    val wide = rememberKargaMetrics().wide
    Column(
        modifier
            .fillMaxWidth()
            .clip(KargaShapes.lg)
            .background(KargaTokenColors.bgSurfaceRaised, KargaShapes.lg)
            .border(1.dp, KargaTokenColors.borderStrong, KargaShapes.lg)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (state == KargaApprovalState.Pending) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Image(painterResource(R.drawable.karga_approval_shield), null, Modifier.size(18.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconWarning))
                BasicText(KargaApprovalCopy.TITLE, style = KargaTokenType.label.copy(color = KargaTokenColors.textPrimary))
            }
            BasicText(reason, style = KargaTokenType.callout.copy(color = KargaTokenColors.textPrimary))
            KargaCommandBlock(command = command, onCopy = onCopy)
            if (wide) {
                // K72: on a wide window the pair keeps the width of its labels, at the end of the card, the primary
                // last, as the dialog's and the clarify card's answers do; More sits under them
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    ApprovalPill(KargaApprovalCopy.REJECT, primary = false, modifier = Modifier.widthIn(min = KargaCanvas.WIDE_ACTION_MIN), onClick = onReject)
                    ApprovalPill(KargaApprovalCopy.RUN, primary = true, modifier = Modifier.widthIn(min = KargaCanvas.WIDE_ACTION_MIN), onClick = onRun)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { MorePill(onClick = onMore) }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ApprovalPill(KargaApprovalCopy.RUN, primary = true, modifier = Modifier.weight(1f), onClick = onRun)
                    ApprovalPill(KargaApprovalCopy.REJECT, primary = false, modifier = Modifier.weight(1f), onClick = onReject)
                }
                MorePill(Modifier.fillMaxWidth(), onClick = onMore)
            }
        } else {
            val rejected = state == KargaApprovalState.Rejected
            val line = state.resolvedLine()
            if (line != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // a denial is the shield, never the success check (DG6 §18)
                    Image(
                        painterResource(if (rejected) R.drawable.karga_approval_shield else R.drawable.karga_approval_check),
                        null,
                        Modifier.size(18.dp),
                        colorFilter = ColorFilter.tint(if (rejected) KargaTokenColors.iconWarning else KargaTokenColors.statusOk),
                    )
                    BasicText(line, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary))
                }
            }
            BasicText(
                command,
                style = KargaTokenType.code.copy(color = KargaTokenColors.textSecondary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The command in a sunken block, with its shell name and Copy (Figma `Command`, F11.01 and F13.03). Long commands scroll sideways. */
@Composable
internal fun KargaCommandBlock(command: String, onCopy: () -> Unit, language: String = KargaApprovalCopy.BASH) {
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
            BasicText(language, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary), modifier = Modifier.weight(1f))
            Row(
                Modifier
                    .clip(KargaShapes.xs)
                    .clickable(role = Role.Button, onClick = onCopy)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Image(painterResource(R.drawable.karga_chat_copy), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textSecondary))
                BasicText(KargaApprovalCopy.COPY, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 12.dp),
        ) {
            BasicText(command, style = KargaTokenType.code.copy(color = KargaTokenColors.textPrimary))
        }
    }
}

/** Run (inverse, primary) and Reject (outlined) pills, 40 dp high (Figma `Run`, `Reject`). */
@Composable
private fun ApprovalPill(label: String, primary: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .height(40.dp)
            .clip(KargaShapes.pill)
            .then(if (primary) Modifier else Modifier.border(1.dp, KargaTokenColors.borderDefault, KargaShapes.pill))
            .background(if (primary) KargaTokenColors.bgInverse else KargaTokenColors.bgSurface, KargaShapes.pill)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            label,
            style = KargaTokenType.label.copy(color = if (primary) KargaTokenColors.textInverse else KargaTokenColors.textPrimary),
            maxLines = 1,
        )
    }
}

/** More approval options: a 32 dp centred text pill under the actions (Figma `More`); [modifier] says how wide its row is. */
@Composable
private fun MorePill(modifier: Modifier = Modifier, onClick: () -> Unit) {
    Row(
        modifier
            .height(32.dp)
            .clip(KargaShapes.pill)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Image(painterResource(R.drawable.karga_approval_more), null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(KargaTokenColors.textPrimary))
        Box(Modifier.size(8.dp))
        BasicText(KargaApprovalCopy.MORE, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textPrimary))
    }
}

/** More approval options (Figma F11.02): the three answers that go beyond Run, each with the rule it creates. */
@Composable
fun KargaApprovalOptionsSheet(
    onAllowSession: () -> Unit,
    onAlwaysAllow: () -> Unit,
    onRejectWithReason: () -> Unit,
    onClose: () -> Unit,
    /** DG6 §18: reject with a reason is offered only with a supported route (none in the inspected schemas). */
    rejectWithReasonSupported: Boolean = false,
    modifier: Modifier = Modifier,
) {
    KargaListSheet(
        title = null,
        rows = listOfNotNull(
            KargaSheetRow(R.drawable.karga_sheet_row_session, KargaApprovalCopy.ALLOW_SESSION, detail = KargaApprovalCopy.ALLOW_SESSION_DETAIL, onClick = onAllowSession),
            KargaSheetRow(R.drawable.karga_sheet_row_always, KargaApprovalCopy.ALWAYS, detail = KargaApprovalCopy.ALWAYS_DETAIL, onClick = onAlwaysAllow),
            if (rejectWithReasonSupported) {
                KargaSheetRow(R.drawable.karga_sheet_row_reject, KargaApprovalCopy.REJECT_WITH_REASON, detail = KargaApprovalCopy.REJECT_WITH_REASON_DETAIL, onClick = onRejectWithReason)
            } else {
                null
            },
        ),
        onClose = onClose,
        modifier = modifier,
    )
}

/** Always allow this command? (Figma F11.03): a confirm dialog that names the pattern and the host. */
@Composable
fun KargaAlwaysAllowDialog(
    command: String,
    host: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    KargaDialog(
        title = KargaApprovalCopy.ALWAYS_TITLE,
        body = KargaApprovalCopy.alwaysBody(command, host),
        confirmLabel = KargaApprovalCopy.ALWAYS_CONFIRM,
        onConfirm = onConfirm,
        cancelLabel = KargaApprovalCopy.CANCEL,
        onCancel = onCancel,
        modifier = modifier,
    )
}
