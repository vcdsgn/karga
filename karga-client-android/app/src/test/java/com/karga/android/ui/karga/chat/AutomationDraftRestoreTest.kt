package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.assertTextContains
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.chat.AutomationJob
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.ScheduleVerdict
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.karga.android.debug.KargaChatRoutePreview

/**
 * A theme change recreates the activity, every evening at sunset when the system switches to dark. Found on the
 * S9: Karga came back on the chat, the automations list gone and a half-written draft with it. These drive the
 * real route through the saved-instance-state path such a recreate takes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class AutomationDraftRestoreTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val saveReply = CompletableDeferred<Boolean?>()

    @After
    fun reset() {
        scope.cancel()
        saveReply.cancel()
        KargaTokenColors.select(light = false)
    }

    private fun port(inFlight: Boolean = false): TypedChatPort = object : TypedChatPort {
        override fun send(text: String) = emptyFlow<TypedChatUpdate>()
        override suspend fun chats() = ChatListRead.Rows(emptyList<ChatSummary>())
        override suspend fun automations() = listOf(AutomationJob("j1", "Disk check", "every friday 17:00", "p", true, false, null, null, null, null))
        override suspend fun parseSchedule(text: String) = ScheduleVerdict.Parsed("cron", "Every Monday at 09:00", "0 9 * * 1")
        override suspend fun createAutomation(name: String, schedule: String, prompt: String): Boolean? = if (inFlight) saveReply.await() else true
    }

    /** Opens the automations list on the real route and hands back the saved-instance-state lever. */
    private fun openList(port: TypedChatPort): StateRestorationTester {
        val mic = object : VoiceCapture {
            override val frames = emptyFlow<VoiceCapture.Frame>()
            override fun start() = Unit
            override fun stop() = Unit
        }
        val live = KargaLiveChat(scope, SttController(mic, StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, port)
        // the tester owns setContent: that is how it captures and replays the saved state
        val restoration = StateRestorationTester(compose)
        restoration.setContent { KargaChatRoutePreview(live, dictationOn = false, serverHost = "studio") }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Automations").performClick()
        compose.onNodeWithText("Disk check").assertIsDisplayed()
        return restoration
    }

    private fun reachReview() {
        compose.onNodeWithText("New automation").performClick()
        compose.onNodeWithContentDescription("Name").performTextInput("Sunset draft")
        compose.onNodeWithContentDescription("Instructions").performTextInput("Say good evening")
        compose.onNodeWithText("Continue").performClick()
        compose.onNodeWithText("Review schedule").performClick()
        compose.onNodeWithText("3 of 3 · Review").assertIsDisplayed()
    }

    @Test
    fun `the list stays open across a recreate`() {
        val restoration = openList(port())
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Automations").assertIsDisplayed()
        compose.onNodeWithText("Disk check").assertIsDisplayed()
    }

    @Test
    fun `a half-written automation survives a recreate`() {
        val restoration = openList(port())
        compose.onNodeWithText("New automation").performClick()
        compose.onNodeWithContentDescription("Name").performTextInput("Sunset draft")
        compose.onNodeWithContentDescription("Instructions").performTextInput("Say good evening")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("1 of 3 · Task").assertIsDisplayed()
        compose.onNodeWithContentDescription("Name").assertTextContains("Sunset draft")
        compose.onNodeWithContentDescription("Instructions").assertTextContains("Say good evening")
    }

    @Test
    fun `the review keeps Hermes's verdict across a recreate`() {
        val restoration = openList(port())
        reachReview()
        compose.onNodeWithText("0 9 * * 1").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("3 of 3 · Review").assertIsDisplayed()
        compose.onNodeWithText("0 9 * * 1").assertIsDisplayed()
        compose.onNodeWithText("Save automation").assertIsEnabled()
    }

    @Test
    fun `a save in flight at the recreate is not confirmed, never a second Save`() {
        val restoration = openList(port(inFlight = true))
        reachReview()
        compose.onNodeWithText("Save automation").performClick()
        compose.onNodeWithText(KargaCreateCopy.SAVING).assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("3 of 3 · Review").assertIsDisplayed()
        compose.onNodeWithText(KargaCreateCopy.UNCONFIRMED, substring = true).assertIsDisplayed()
        compose.onNodeWithText("Back to automations").assertIsDisplayed()
        compose.onNodeWithText("Save automation").assertDoesNotExist()
    }
}
