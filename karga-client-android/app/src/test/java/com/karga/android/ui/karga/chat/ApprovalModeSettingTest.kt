package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.TypedChatPort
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
import com.karga.android.debug.KargaChatRoutePreview

/**
 * K42: the approval mode is settable from Settings, the way Hermes Desktop sets it. DG6 §30: the sheet only requests;
 * the host confirms by naming the server and the old and new mode, and only then writes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ApprovalModeSettingTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun reset() {
        scope.cancel()
        KargaTokenColors.select(light = false)
    }

    private class Port(var mode: String?, private val reply: Boolean?) : TypedChatPort {
        val writes = mutableListOf<String>()
        override fun send(text: String) = emptyFlow<TypedChatUpdate>()
        override suspend fun chats() = ChatListRead.Rows(emptyList<ChatSummary>())
        override suspend fun setting(key: String): String? = if (key == "approvals.mode") mode else null
        override suspend fun setApprovalMode(mode: String): Boolean? {
            writes += mode
            if (reply == true) this.mode = mode
            return reply
        }
    }

    private fun openSettings(port: TypedChatPort) {
        val mic = object : VoiceCapture {
            override val frames = emptyFlow<VoiceCapture.Frame>()
            override fun start() = Unit
            override fun stop() = Unit
        }
        val live = KargaLiveChat(scope, SttController(mic, StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, port)
        compose.setContent { KargaChatRoutePreview(live, dictationOn = false, serverHost = "studio") }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithContentDescription("Settings").performClick()
    }

    private fun askForOff() {
        compose.onNodeWithText("Approvals").performClick()
        compose.onNodeWithText("When a command looks dangerous on studio").assertIsDisplayed()
        // "Off" is also the Dictation row's value beneath the sheet: the choice is addressed by its own rule
        compose.onNode(hasText("Off") and hasText("Never asks, just runs")).performClick()
    }

    @Test
    fun `the row shows the server's mode and the sheet names the server`() {
        openSettings(Port("manual", reply = true))
        compose.onNodeWithText("Manual").assertIsDisplayed()
        compose.onNodeWithText("Approvals").performClick()
        compose.onNodeWithText("Approval mode").assertIsDisplayed()
        compose.onNodeWithText("When a command looks dangerous on studio").assertIsDisplayed()
        assertEquals("When a command looks dangerous", KargaSettingsCopy.approvalModeDetail(""))
    }

    @Test
    fun `a change is confirmed before it is written, naming the server and the old and new mode`() {
        val port = Port("manual", reply = true)
        openSettings(port)
        askForOff()
        compose.onNodeWithText("Change the approval mode?").assertIsDisplayed()
        compose.onNodeWithText("On studio, from Manual to Off. Hermes will run commands without asking, in every chat on that server.").assertIsDisplayed()
        assertEquals("nothing is written before the confirmation", emptyList<String>(), port.writes)

        compose.onNodeWithText("Change").performClick()
        compose.waitUntil(5_000) { port.writes.isNotEmpty() }
        assertEquals(listOf("off"), port.writes)
        compose.onNodeWithText("studio: approval mode Manual → Off").assertIsDisplayed()
        compose.onNodeWithText("Change the approval mode?").assertDoesNotExist()
    }

    @Test
    fun `Cancel writes nothing`() {
        val port = Port("manual", reply = true)
        openSettings(port)
        askForOff()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertEquals(emptyList<String>(), port.writes)
        compose.onNodeWithText("Change the approval mode?").assertDoesNotExist()
        compose.onNodeWithText("Manual").assertIsDisplayed()
    }

    @Test
    fun `a refusal is said, and the row keeps the server's mode`() {
        val port = Port("smart", reply = false)
        openSettings(port)
        compose.onNodeWithText("Smart").assertIsDisplayed()
        compose.onNodeWithText("Approvals").performClick()
        compose.onNodeWithText("When a command looks dangerous on studio").assertIsDisplayed()
        compose.onNode(hasText("Off") and hasText("Never asks, just runs")).performClick()
        compose.onNodeWithText("Change").performClick()
        compose.waitUntil(5_000) { port.writes.isNotEmpty() }
        compose.onNodeWithText("Hermes didn’t accept that mode. Try again.").assertIsDisplayed()
        compose.onNodeWithText("Smart").assertIsDisplayed()
        // No "Off" anywhere: nothing claims the approval mode changed (the Dictation row reads "Dictation off", F25.01)
        assertEquals(0, compose.onAllNodesWithText("Off").fetchSemanticsNodes().size)
    }
}
