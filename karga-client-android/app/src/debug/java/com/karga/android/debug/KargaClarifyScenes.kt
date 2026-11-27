package com.karga.android.debug

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.karga.chat.KargaChatTopBar
import com.karga.android.ui.karga.chat.KargaClarifyAnswered
import com.karga.android.ui.karga.chat.KargaClarifyCard
import com.karga.android.ui.karga.chat.KargaClarifySelection
import com.karga.android.ui.karga.chat.KargaComposer
import com.karga.android.ui.karga.chat.KargaReasoningRow
import com.karga.android.ui.karga.chat.KargaToolRow
import com.karga.android.ui.karga.chat.KargaToolStatus
import com.karga.android.ui.karga.chat.KargaUserMessage

/** The three Flow 12 frames: the question, the own-answer row in use, and the answered turn. */
/** Unselected is the real starting state (DG6 §19); Question is the pictured choice. */
internal enum class ClarifyFrame { Unselected, Question, OwnAnswer, Answered }

internal const val CLARIFY_PROMPT = "Set up a retention policy for the backups."
internal const val CLARIFY_QUESTION = "Which snapshots should I keep?"
internal val CLARIFY_OPTIONS = listOf("Keep the last 7 daily", "Keep the last 30 daily", "Keep weekly for 3 months")
internal const val CLARIFY_ANSWER = "Keep 30 daily and 12 monthly"

/** One Flow 12 chat frame (F12.01–F12.03) over the composer. Callbacks default to no-ops; chat wiring is later. */
@Composable
internal fun ClarifyFlowScene(frame: ClarifyFrame) {
    Box(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        Column(Modifier.fillMaxSize()) {
            KargaChatTopBar(model = "Sonnet 4.5", subtitle = "studio · karga", onMenu = {}, onModel = {}, onNewChat = {})
            Column(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                KargaUserMessage(text = CLARIFY_PROMPT)
                KargaReasoningRow(summary = "Thought for 4s", detail = "", expanded = false, onToggle = {})
                when (frame) {
                    ClarifyFrame.Unselected -> KargaClarifyCard(
                        question = CLARIFY_QUESTION,
                        options = CLARIFY_OPTIONS,
                        selection = null,
                        otherText = "",
                        onSelect = {},
                        onOtherText = {},
                        onSkip = {},
                        onConfirm = {},
                    )
                    ClarifyFrame.Question -> KargaClarifyCard(
                        question = CLARIFY_QUESTION,
                        options = CLARIFY_OPTIONS,
                        selection = KargaClarifySelection.Option(1),
                        otherText = "",
                        onSelect = {},
                        onOtherText = {},
                        onSkip = {},
                        onConfirm = {},
                    )
                    ClarifyFrame.OwnAnswer -> KargaClarifyCard(
                        question = CLARIFY_QUESTION,
                        options = CLARIFY_OPTIONS,
                        selection = KargaClarifySelection.Other,
                        otherText = CLARIFY_ANSWER,
                        onSelect = {},
                        onOtherText = {},
                        onSkip = {},
                        onConfirm = {},
                    )
                    ClarifyFrame.Answered -> {
                        KargaClarifyAnswered(question = CLARIFY_QUESTION, answer = CLARIFY_ANSWER)
                        KargaToolRow(
                            icon = R.drawable.karga_chat_tool,
                            title = "Editing file",
                            target = "/etc/restic/retention.conf",
                            status = KargaToolStatus.Done,
                        )
                    }
                }
            }
            KargaComposer(
                value = "",
                onValueChange = {},
                dictationOn = true,
                onSend = {},
                onDictate = {},
                onAttach = {},
                busy = true,
                onStop = {},
            )
        }
    }
}
