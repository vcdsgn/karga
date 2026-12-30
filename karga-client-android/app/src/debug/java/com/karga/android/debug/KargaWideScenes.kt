package com.karga.android.debug

import androidx.compose.runtime.Composable
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.ToolCall
import com.karga.android.ui.chat.ToolDetail
import com.karga.android.ui.chat.TurnApproval
import com.karga.android.ui.chat.TurnQuestion
import com.karga.android.ui.chat.TurnSecret
import com.karga.android.ui.chat.TurnSecretKind
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.karga.chat.KargaVoiceState
import com.karga.android.debug.KargaChatScreenPreview

/**
 * The states of the real chat screen that the reading width (K72) changes, drawn for the renders at phone,
 * foldable and tablet sizes (`WideLayoutRenderTest`). Every frame is the screen as the app composes it, over
 * synthetic data; nothing here talks to a server.
 */
internal enum class WideFrame { TableReply, Approval, Dictation, Clarify, Secret, WideTable }

/** The four-column table V saw stretched across the screen (K73). */
internal val DRIVE_TABLE = """
| Drive | Size | Temp | Health |
|---|---|---|---|
| sda | 512 GB | 42 °C | OK |
| sdb | 4 TB | 38 °C | OK |
| nvme0n1 | 2 TB | 51 °C | Warning |
""".trimIndent()

internal const val WIDE_PRUNE_COMMAND = "find /var/backups -mtime +30 -delete"

private val COMPLETE = TypedChatTurn.Status.Complete
private val SENDING = TypedChatTurn.Status.Sending

/** One chat frame with an idle composer and the given turns. */
@Composable
internal fun WideLayoutScene(frame: WideFrame) {
    when (frame) {
        WideFrame.TableReply -> WideChat(
            TypedChatState(
                turns = listOf(TypedChatTurn("How are the drives doing?", "Nothing to worry about yet. Here is the pool:\n\n$DRIVE_TABLE", COMPLETE)),
            ),
        )
        // F11.01 on a wide window: the card in the reading column, Run and Reject the width of their labels
        WideFrame.Approval -> WideChat(
            TypedChatState(
                turns = listOf(
                    TypedChatTurn(
                        "Yes, prune them.", status = SENDING,
                        tools = listOf(
                            ToolCall(
                                kind = ToolCall.Kind.Terminal, title = "Waiting for approval", target = WIDE_PRUNE_COMMAND, running = true,
                                detail = ToolDetail(heading = "Run command", subtitle = "terminal", inputLanguage = "bash", input = WIDE_PRUNE_COMMAND),
                            ),
                        ),
                        approval = TurnApproval(
                            requestId = "approval-1", command = WIDE_PRUNE_COMMAND,
                            reason = "Delete 14 snapshots older than 30 days in /var/backups.", allowSession = true, allowAlways = true,
                        ),
                    ),
                ),
            ),
        )
        // F07.03 on a wide window: the recording bar in the reading column
        WideFrame.Dictation -> WideChat(
            TypedChatState(
                turns = listOf(
                    TypedChatTurn(
                        "Why did the nightly backup fail?",
                        "The backup stopped at 03:12: the disk was full. /var/backups is at 98% (38 GB free of 1.8 TB).\n\n" +
                            "Snapshots older than 30 days take 41 GB. Want me to prune them?",
                        COMPLETE,
                    ),
                ),
            ),
            voice = KargaVoiceState.Recording("0:07"),
        )
        // F12.01 on a wide window: the question card in the reading column
        WideFrame.Clarify -> WideChat(
            TypedChatState(
                turns = listOf(
                    TypedChatTurn(
                        "Prune the old backups.", status = SENDING,
                        tools = listOf(ToolCall(kind = ToolCall.Kind.File, title = "Listed snapshots", target = "/var/backups", running = false)),
                        question = TurnQuestion(
                            requestId = "question-1", question = "Which snapshots should I prune?",
                            options = listOf("Snapshots older than 30 days", "Only the nightly fulls"),
                        ),
                    ),
                ),
            ),
        )
        WideFrame.Secret -> WideChat(
            TypedChatState(
                turns = listOf(
                    TypedChatTurn(
                        "What's the weather in Lisbon tomorrow?", status = SENDING,
                        tools = listOf(ToolCall(kind = ToolCall.Kind.File, title = "Waiting for a secret", target = "OPENWEATHER_API_KEY", running = true)),
                        secret = TurnSecret("secret-1", TurnSecretKind.Secret, "OPENWEATHER_API_KEY · weather skill"),
                    ),
                ),
            ),
        )
        // a table wider than any screen: the first column pinned, the rest scrolling (K73)
        WideFrame.WideTable -> WideChat(
            TypedChatState(turns = listOf(TypedChatTurn("Here is the inventory.", WIDE_REPLY_TABLE, COMPLETE))),
        )
    }
}

/** The real screen with the frames' callbacks as no-ops, as the frame tests compose it. */
@Composable
private fun WideChat(state: TypedChatState, voice: KargaVoiceState = KargaVoiceState.Idle) {
    KargaChatScreenPreview(
        state = state, model = "Sonnet 4.5", subtitle = "studio · karga",
        dictationOn = true, onDraftChange = {}, onSend = {}, onChatOptions = {}, onMenu = {}, onModel = {},
        onDictate = {},
        voice = voice,
        serverName = "studio",
        onVoiceCancel = {}, onVoiceFinish = {},
        onToolOpen = {}, onToolDetailClose = {},
        onCopyText = {},
    )
}
