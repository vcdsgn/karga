package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.ui.chat.ChatBranchResult
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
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
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StoredChatBranchRouteTest {
    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun cancelScope() = scope.cancel()

    @Test
    fun `branch targets the selected duplicate title and retry keeps the draft and request key`() {
        val calls = mutableListOf<Pair<String, String>>()
        val opened = mutableListOf<String>()
        val originals = listOf(ChatSummary("first", "Same title", 1.0), ChatSummary("second", "Same title", 2.0))
        val port = object : TypedChatPort {
            override fun send(text: String) = emptyFlow<TypedChatUpdate>()
            override suspend fun chats() = ChatListRead.Rows(if (calls.size < 2) originals else originals + ChatSummary("child", "New branch", 3.0))
            override suspend fun openChat(id: String): ChatOpen {
                opened += id
                return ChatOpen.Opened(emptyList())
            }
            override suspend fun branchChat(parentId: String, requestKey: String): ChatBranchResult {
                calls += parentId to requestKey
                return if (calls.size == 1) ChatBranchResult.Unconfirmed else ChatBranchResult.Created("child")
            }
        }
        val mic = object : VoiceCapture {
            override val frames = emptyFlow<VoiceCapture.Frame>()
            override fun start() = Unit
            override fun stop() = Unit
        }
        val voice = SttController(mic, StubEngine(), scope, hasMicrophonePermission = { false })
        val live = KargaLiveChat(scope, voice, { SttSettings() }, port)
        live.chat.edit("Unsent draft")
        compose.setContent { KargaChatRoutePreview(live, dictationOn = false, serverHost = "studio") }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Search chats").performClick()

        fun branchSecondRow() {
            compose.onAllNodesWithContentDescription("More actions", useUnmergedTree = true)[1].performClick()
            compose.onNodeWithText("Branch").performClick()
        }
        branchSecondRow()
        compose.onNodeWithText(KargaChatsCopy.BRANCH_UNCONFIRMED).assertIsDisplayed()
        branchSecondRow()
        compose.onNodeWithText(KargaChatsCopy.BRANCH_CREATED).assertIsDisplayed()
        compose.onNodeWithText("New branch").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf("second", "second"), calls.map { it.first })
            assertEquals(1, calls.map { it.second }.distinct().size)
            assertEquals(emptyList<String>(), opened)
            assertEquals("Unsent draft", live.chat.state.value.draft)
        }
    }
}
