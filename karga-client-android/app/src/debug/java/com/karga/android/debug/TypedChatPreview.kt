package com.karga.android.debug

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.tooling.preview.Preview
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.ToolCall
import com.karga.android.ui.chat.TypedChatUpdate
import com.karga.android.ui.karga.chat.KargaSuggestion
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow

private val suggestions = listOf(
    KargaSuggestion("Check my server", "disk, services, backups"),
    KargaSuggestion("Summarize my inbox", "since yesterday"),
    KargaSuggestion("Continue the NAS plan", "from Tuesday"),
    KargaSuggestion("What runs tonight?", "scheduled automations"),
)

private const val PreviewSubtitle = "studio · karga"
private const val PreviewModel = "Sonnet 4.5"
internal const val FixtureReply = "The backup stopped at 03:12: the disk was full. /var/backups is at 98% (38 GB free of 1.8 TB).\n\nSnapshots older than 30 days take 41 GB. Want me to prune them?"

internal val fixtureChatPort = TypedChatPort {
    flow {
        delay(300)
        emit(TypedChatUpdate.Delta(FixtureReply))
        emit(TypedChatUpdate.Complete)
    }
}

/** Android Studio interactive preview only. Never starts the legacy app runtime. */
@Composable
internal fun FixtureTypedChat(port: TypedChatPort = fixtureChatPort, dictationOn: Boolean = false) {
    val scope = rememberCoroutineScope()
    val controller = remember(port, scope) { TypedChatController(port, scope) }
    val state by controller.state.collectAsState()
    KargaChatScreen(
        state = state,
        model = PreviewModel,
        subtitle = PreviewSubtitle,
        suggestions = suggestions,
        dictationOn = dictationOn,
        onDraftChange = controller::edit,
        onSend = controller::send,
        onNewChat = controller::newChat,
        onMenu = {},
        onModel = {},
        onSuggestion = { controller.edit(it.title) },
        onAttach = {},
        onDictate = {},
    )
}

@Preview(name = "F05.03 home · dictation off", widthDp = 412, heightDp = 915)
@Composable
private fun ChatHomePreview() = FixtureTypedChat(dictationOn = false)

@Preview(name = "F06.06 done · dictation on", widthDp = 412, heightDp = 915)
@Composable
private fun ChatDonePreview() = KargaChatScreen(
    state = TypedChatState(turns = listOf(TypedChatTurn("Why did the nightly backup fail?", FixtureReply, TypedChatTurn.Status.Complete))),
    model = PreviewModel,
    subtitle = PreviewSubtitle,
    suggestions = suggestions,
    dictationOn = true,
    onDraftChange = {},
    onSend = {},
    onNewChat = {},
    onMenu = {},
    onModel = {},
    onSuggestion = {},
    onAttach = {},
    onDictate = {},
)
