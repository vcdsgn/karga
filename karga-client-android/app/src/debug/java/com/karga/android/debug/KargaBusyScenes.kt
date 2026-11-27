package com.karga.android.debug

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.chat.KargaBusyCopy
import com.karga.android.ui.karga.chat.KargaBusyMode
import com.karga.android.ui.karga.chat.KargaBusyModeSheet
import com.karga.android.ui.karga.chat.KargaChatTopBar
import com.karga.android.ui.karga.chat.KargaComposer
import com.karga.android.ui.karga.chat.KargaQueuedMessage
import com.karga.android.ui.karga.chat.KargaReasoningRow
import com.karga.android.ui.karga.chat.KargaToolRow
import com.karga.android.ui.karga.chat.KargaToolStatus
import com.karga.android.ui.karga.chat.KargaUserMessage
import com.karga.android.ui.karga.kit.KargaScrim

/** The Flow 14 frames: typing while busy, the mode sheet, a queued message, a stopped turn, and the two drafts. */
internal enum class BusyFrame { Typing, ModeSheet, Queued, Stopped, QueueDraft, InterruptDraft }

internal const val BUSY_PROMPT = "Why did the nightly backup fail?"
internal const val BUSY_LOG = "/var/log/backup/nightly.log"
internal const val BUSY_COMMAND = "df -h /var/backups"
internal const val BUSY_FOLLOW_UP = "Also check the photo sync job"
internal const val BUSY_HOST = "studio"

/** One Flow 14 chat frame over the busy composer. The sheet, queued row and drafts follow the frame's order. */
@Composable
internal fun BusyFlowScene(frame: BusyFrame) {
    val stopped = frame == BusyFrame.Stopped
    val mode = when (frame) {
        BusyFrame.QueueDraft -> KargaBusyMode.Queue
        BusyFrame.InterruptDraft -> KargaBusyMode.Interrupt
        else -> KargaBusyMode.Steer
    }
    // F14.01 has the follow-up typed, the drafts are empty with their chip, and the rest show the stop control.
    val typed = if (frame == BusyFrame.Typing) BUSY_FOLLOW_UP else ""
    val chip: KargaBusyMode? = when (frame) {
        BusyFrame.Typing, BusyFrame.ModeSheet, BusyFrame.QueueDraft, BusyFrame.InterruptDraft -> mode
        else -> null
    }
    Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        Column(Modifier.fillMaxSize()) {
            KargaChatTopBar(model = "Sonnet 4.5", subtitle = "studio · karga", onMenu = {}, onModel = {}, onNewChat = {})
            Column(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (!stopped) KargaUserMessage(text = BUSY_PROMPT)
                KargaReasoningRow(summary = if (stopped) "Thought for 6s" else "Thinking", detail = "", expanded = false, onToggle = {})
                KargaToolRow(icon = R.drawable.karga_chat_tool, title = "Read log", target = BUSY_LOG, status = KargaToolStatus.Done)
                if (stopped) {
                    KargaToolRow(icon = R.drawable.karga_chat_terminal, title = KargaBusyCopy.STOPPED, target = BUSY_COMMAND, status = KargaToolStatus.Stopped)
                    BasicText(KargaBusyCopy.YOU_STOPPED, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
                    KargaUserMessage(text = BUSY_FOLLOW_UP)
                } else {
                    KargaToolRow(icon = R.drawable.karga_chat_terminal, title = "Running command", target = BUSY_COMMAND, status = KargaToolStatus.Running)
                }
            }
            if (frame == BusyFrame.Queued) {
                KargaQueuedMessage(
                    text = BUSY_FOLLOW_UP,
                    onSteerNow = {},
                    onRemove = {},
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            KargaComposer(
                value = typed,
                onValueChange = {},
                dictationOn = true,
                onSend = {},
                onDictate = {},
                onAttach = {},
                // DG6 §21: once stopped, no Stop control unless another turn has started
                busy = frame != BusyFrame.Stopped,
                onStop = {},
                busyMode = chip,
                onBusyMode = {},
            )
        }
        if (frame == BusyFrame.ModeSheet) {
            KargaScrim(onDismiss = null)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                KargaBusyModeSheet(
                    selected = KargaBusyMode.Steer,
                    queueDefault = true,
                    host = BUSY_HOST,
                    onSelect = {},
                    onRequestQueueDefault = {},
                    onClose = {},
                )
            }
        }
    }
}
