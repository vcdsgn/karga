package com.karga.android.debug

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.karga.chat.KargaAlwaysAllowDialog
import com.karga.android.ui.karga.chat.KargaApprovalCard
import com.karga.android.ui.karga.chat.KargaApprovalCopy
import com.karga.android.ui.karga.chat.KargaApprovalOptionsSheet
import com.karga.android.ui.karga.chat.KargaApprovalState
import com.karga.android.ui.karga.chat.KargaAssistantMessage
import com.karga.android.ui.karga.chat.KargaChatTopBar
import com.karga.android.ui.karga.chat.KargaComposer
import com.karga.android.ui.karga.chat.KargaReasoningRow
import com.karga.android.ui.karga.chat.KargaToolRow
import com.karga.android.ui.karga.chat.KargaToolStatus
import com.karga.android.ui.karga.chat.KargaUserMessage
import com.karga.android.ui.karga.kit.KargaScrim

/** Which layer sits above the chat in an approval frame. */
internal enum class ApprovalOverlay { None, Options, AlwaysDialog }

private const val APPROVAL_PROMPT = "Yes, prune them."
private const val APPROVAL_COMMAND = "find /var/backups -mtime +30 -delete"
private const val APPROVAL_REASON = "Delete 14 snapshots older than 30 days in /var/backups."
private const val APPROVAL_HOST = "studio"
private const val APPROVAL_REPLY = "Done. Deleted 14 snapshots and freed 41 GB. /var/backups is now at 76%. " +
    "Tonight's backup should have room; I'll check it tomorrow morning if you want."

/**
 * One chat frame of Flow 11 (F11.01–F11.05): the turn with its approval, over the composer, with an optional overlay.
 * Callbacks default to no-ops so the frame renders on its own; the chat wiring is a later step.
 */
@Composable
internal fun ApprovalFlowScene(
    state: KargaApprovalState,
    tool: KargaToolStatus?,
    cardFirst: Boolean,
    busy: Boolean,
    overlay: ApprovalOverlay = ApprovalOverlay.None,
    replyDone: Boolean = false,
    onRun: () -> Unit = {},
    onReject: () -> Unit = {},
    onMore: () -> Unit = {},
    onAllowSession: () -> Unit = {},
    onAlwaysAllow: () -> Unit = {},
    onRejectWithReason: () -> Unit = {},
    onConfirmAlways: () -> Unit = {},
    onDismiss: () -> Unit = {},
) {
    val card: @Composable () -> Unit = {
        KargaApprovalCard(
            command = APPROVAL_COMMAND,
            reason = APPROVAL_REASON,
            state = state,
            onCopy = {},
            onRun = onRun,
            onReject = onReject,
            onMore = onMore,
        )
    }
    val toolRow: @Composable () -> Unit = {
        if (tool != null) {
            val title = when (tool) {
                KargaToolStatus.Waiting -> KargaApprovalCopy.WAITING
                KargaToolStatus.Running -> KargaApprovalCopy.RUNNING
                KargaToolStatus.Done -> KargaApprovalCopy.RAN
                KargaToolStatus.Stopped -> "Stopped"
            }
            KargaToolRow(icon = R.drawable.karga_chat_terminal, title = title, target = APPROVAL_COMMAND, status = tool)
        }
    }
    Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        Column(Modifier.fillMaxSize()) {
            KargaChatTopBar(model = "Sonnet 4.5", subtitle = "studio · karga", onMenu = {}, onModel = {}, onNewChat = {})
            Column(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                KargaUserMessage(text = APPROVAL_PROMPT)
                KargaReasoningRow(summary = "Thought for 3s", detail = "", expanded = false, onToggle = {})
                if (cardFirst) {
                    card()
                    toolRow()
                } else {
                    toolRow()
                    card()
                }
                if (replyDone) {
                    KargaAssistantMessage(
                        paragraphs = listOf(APPROVAL_REPLY),
                        onCopy = {},
                        onRetry = {},
                        onBranch = {},
                        onMore = {},
                    )
                }
            }
            KargaComposer(
                value = "",
                onValueChange = {},
                dictationOn = true,
                onSend = {},
                onDictate = {},
                onAttach = {},
                busy = busy,
                onStop = {},
            )
        }
        when (overlay) {
            ApprovalOverlay.None -> Unit
            ApprovalOverlay.Options -> {
                KargaScrim(onDismiss = onDismiss)
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    KargaApprovalOptionsSheet(
                        onAllowSession = onAllowSession,
                        onAlwaysAllow = onAlwaysAllow,
                        onRejectWithReason = onRejectWithReason,
                        onClose = onDismiss,
                    )
                }
            }
            ApprovalOverlay.AlwaysDialog -> {
                KargaScrim(onDismiss = onDismiss)
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    KargaAlwaysAllowDialog(
                        command = APPROVAL_COMMAND,
                        host = APPROVAL_HOST,
                        onConfirm = onConfirmAlways,
                        onCancel = onDismiss,
                    )
                }
            }
        }
    }
}
