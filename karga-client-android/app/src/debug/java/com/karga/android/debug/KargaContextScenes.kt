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
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.karga.chat.KargaAssistantMessage
import com.karga.android.ui.karga.chat.KargaChatTopBar
import com.karga.android.ui.karga.chat.KargaComposer
import com.karga.android.ui.karga.chat.KargaCompressedRow
import com.karga.android.ui.karga.chat.KargaCompressingRow
import com.karga.android.ui.karga.chat.KargaContextCopy
import com.karga.android.ui.karga.chat.KargaContextRow
import com.karga.android.ui.karga.chat.KargaContextSheet
import com.karga.android.ui.karga.chat.KargaNoticeBanner
import com.karga.android.ui.karga.chat.KargaReasoningRow
import com.karga.android.ui.karga.chat.KargaToast
import com.karga.android.ui.karga.chat.KargaUserMessage
import com.karga.android.ui.karga.kit.KargaScrim

/** The four Flow 21 frames: near the limit, the context sheet, compressing, and compressed. */
internal enum class ContextFrame { Tight, Sheet, Compressing, Compressed }

internal const val CONTEXT_PROMPT = "Now do the same for the photo library."
internal const val CONTEXT_START = "Started. This chat is long, so older steps may be summarized soon."
internal val CONTEXT_ROWS = listOf(
    KargaContextRow("Conversation", "128k"),
    KargaContextRow("Tool results", "31k"),
    KargaContextRow("System & skills", "14k"),
    KargaContextRow("Files", "3k"),
)

/** One Flow 21 chat frame. The banner, the sheet, the compressing row and the compressed toast follow the frame. */
@Composable
internal fun ContextFlowScene(frame: ContextFrame) {
    Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        Column(Modifier.fillMaxSize()) {
            KargaChatTopBar(model = "Sonnet 4.5", subtitle = "studio · karga", onMenu = {}, onModel = {}, onNewChat = {})
            Column(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (frame == ContextFrame.Compressed) {
                    KargaCompressedRow(before = "176k", after = "38k", turns = 42)
                }
                KargaUserMessage(text = CONTEXT_PROMPT)
                if (frame != ContextFrame.Compressed) {
                    KargaReasoningRow(summary = "Thought for 3s", detail = "", expanded = false, onToggle = {})
                }
                KargaAssistantMessage(paragraphs = listOf(CONTEXT_START), onCopy = {}, onRetry = {}, onBranch = {}, onMore = {})
                if (frame == ContextFrame.Compressing) {
                    KargaCompressingRow(turns = 42)
                }
            }
            if (frame == ContextFrame.Tight || frame == ContextFrame.Sheet) {
                KargaNoticeBanner(
                    text = KargaContextCopy.banner(88),
                    action = KargaContextCopy.DETAILS,
                    onAction = {},
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            if (frame == ContextFrame.Compressed) {
                KargaToast(message = KargaContextCopy.afterCompression(19), modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
            KargaComposer(
                value = "",
                onValueChange = {},
                dictationOn = true,
                onSend = {},
                onDictate = {},
                onAttach = {},
                busy = frame == ContextFrame.Compressing,
                onStop = {},
            )
        }
        if (frame == ContextFrame.Sheet) {
            KargaScrim(onDismiss = null)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                KargaContextSheet(
                    model = "Sonnet 4.5",
                    percent = 88,
                    used = "176k",
                    limit = "200k",
                    rows = CONTEXT_ROWS,
                    onCompress = {},
                    onClose = {},
                )
            }
        }
    }
}
