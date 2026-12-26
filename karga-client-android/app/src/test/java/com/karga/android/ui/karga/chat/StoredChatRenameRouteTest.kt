package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.chat.ChatRenameResult
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.karga.android.debug.KargaChatRoutePreview

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h740dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StoredChatRenameRouteTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After fun reset() {
        scope.cancel()
        KargaTokenColors.select(light = false)
    }

    @Test
    fun `the light rename sheet shows pending input and both actions at 360 dp`() {
        KargaTokenColors.select(light = true)
        compose.setContent {
            KargaRenameChatSheet("Original", "Edited title", true, null, {}, {}, {})
        }
        compose.onNodeWithText("Rename chat").assertIsDisplayed()
        compose.onNodeWithText("Edited title").assertIsDisplayed()
        compose.onNodeWithText("Saving…").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").assertIsNotEnabled()
    }

    @Test
    fun `rename remains on refusal, updates only the selected row on success, and preserves the draft`() {
        val calls = mutableListOf<Pair<String, String>>()
        val firstReply = CompletableDeferred<ChatRenameResult>()
        val port = object : TypedChatPort {
            override fun send(text: String) = emptyFlow<TypedChatUpdate>()
            override suspend fun chats() = ChatListRead.Rows(listOf(ChatSummary("first", "Same title", 1.0), ChatSummary("second", "Same title", 2.0)))
            override suspend fun renameChat(id: String, title: String, requestKey: String): ChatRenameResult {
                calls += id to title
                return if (calls.size == 1) firstReply.await() else ChatRenameResult.Renamed("Server title")
            }
        }
        val mic = object : VoiceCapture {
            override val frames = emptyFlow<VoiceCapture.Frame>()
            override fun start() = Unit
            override fun stop() = Unit
        }
        val live = KargaLiveChat(scope, SttController(mic, StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, port)
        live.chat.edit("Unsent draft")
        compose.setContent { KargaChatRoutePreview(live, dictationOn = false, serverHost = "studio") }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Search chats").performClick()
        fun openRename() {
            compose.onAllNodesWithContentDescription("More actions", useUnmergedTree = true)[1].performClick()
            compose.onNodeWithText("Rename").performClick()
        }
        openRename()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle { assertEquals(0, calls.size) }
        openRename()
        val field = compose.onNodeWithContentDescription("Chat title")
        field.performTextReplacement("   ")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        field.performTextReplacement(" New title ")
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Saving…").assertIsNotEnabled()
        firstReply.complete(ChatRenameResult.Rejected)
        compose.onNodeWithText("Hermes couldn’t save this title. Try another title or reopen the chat list.").assertIsDisplayed()
        compose.onNodeWithText(" New title ").assertIsDisplayed()
        compose.onNodeWithText("Save").performClick()
        compose.onNodeWithText("Same title").assertIsDisplayed()
        compose.onNodeWithText("Server title").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf("second" to "New title", "second" to "New title"), calls)
            assertEquals("Unsent draft", live.chat.state.value.draft)
        }
    }
}
