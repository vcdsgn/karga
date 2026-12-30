package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performClick
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.chat.AutomationJob
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatUpdate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.karga.android.debug.KargaChatRoutePreview

/**
 * A list that could not be fetched while reconnecting keeps its old rows without a word. Found on the S9 after an
 * unconfirmed save: Hermes had the job (written the moment the server resumed), the list still showed the old four,
 * and a user following the banner's advice would have created the job twice. The list fetches again when Online is back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class AutomationListReconnectTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val connection = MutableStateFlow<ConnectionNote>(ConnectionNote.Reconnecting)

    @After
    fun reset() {
        scope.cancel()
        KargaTokenColors.select(light = false)
    }

    private fun port(fetches: MutableList<String>, answer: () -> List<AutomationJob>?) = object : TypedChatPort {
        override fun send(text: String) = emptyFlow<TypedChatUpdate>()
        override suspend fun chats() = ChatListRead.Rows(emptyList<ChatSummary>())
        override fun connection() = connection
        override suspend fun automations(): List<AutomationJob>? {
            fetches += connection.value.name
            return answer()
        }
    }

    private fun portThatNeverConfirms(jobs: MutableList<AutomationJob>, fetches: MutableList<String>) = object : TypedChatPort {
        override fun send(text: String) = emptyFlow<TypedChatUpdate>()
        override suspend fun chats() = ChatListRead.Rows(emptyList<ChatSummary>())
        override fun connection() = connection
        override suspend fun automations(): List<AutomationJob>? {
            fetches += "list"
            return jobs.toList()
        }
        override suspend fun parseSchedule(text: String) = com.karga.android.ui.chat.ScheduleVerdict.Parsed("cron", "Every Monday at 09:00", "0 9 * * 1")
        override suspend fun createAutomation(name: String, schedule: String, prompt: String): Boolean? {
            fetches += "add"
            jobs += AutomationJob("late", name, "every monday 9:00", prompt, true, false, null, null, null, null)   // Hermes saves it
            return null                                                                                 // but the reply is lost
        }
    }

    private fun openList(port: TypedChatPort) {
        val mic = object : VoiceCapture {
            override val frames = emptyFlow<VoiceCapture.Frame>()
            override fun start() = Unit
            override fun stop() = Unit
        }
        val live = KargaLiveChat(scope, SttController(mic, StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, port)
        compose.setContent { KargaChatRoutePreview(live, dictationOn = false, serverHost = "studio") }
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Automations").performClick()
    }

    private val jobs = mutableListOf(AutomationJob("j1", "Disk check", "every friday 17:00", "p", true, false, null, null, null, null))

    @Test
    fun `a job that reached the server while reconnecting appears when the connection is back`() {
        val fetches = mutableListOf<String>()
        connection.value = ConnectionNote.Online
        openList(port(fetches) { jobs.toList() })
        compose.onNodeWithText("Disk check").assertIsDisplayed()
        assertEquals(listOf("Online"), fetches)

        connection.value = ConnectionNote.Reconnecting
        compose.waitForIdle()
        // the late save: Hermes writes the job while the phone cannot reach it
        jobs += AutomationJob("j2", "Sunset draft", "every monday 9:00", "p", true, false, null, null, null, null)
        assertEquals("no doomed request while reconnecting", listOf("Online"), fetches)

        connection.value = ConnectionNote.Online
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText("Sunset draft")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Sunset draft").assertIsDisplayed()
        compose.onNodeWithText("Disk check").assertIsDisplayed()
        assertEquals("fetched when open, then again once Online is back", listOf("Online", "Online"), fetches)
    }

    @Test
    fun `a list opened while reconnecting fetches once the connection is back, not before`() {
        val fetches = mutableListOf<String>()
        connection.value = ConnectionNote.Reconnecting
        openList(port(fetches) { jobs.toList() })
        compose.onNodeWithText("Automations").assertIsDisplayed()
        compose.onNodeWithText("Disk check").assertDoesNotExist()
        assertEquals(emptyList<String>(), fetches)

        connection.value = ConnectionNote.Online
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText("Disk check")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Disk check").assertIsDisplayed()
        assertEquals(listOf("Online"), fetches)
    }

    @Test
    fun `asking where a job reports tells a lost connection from an old server`() {
        connection.value = ConnectionNote.Online
        var places: List<com.karga.android.ui.chat.DeliveryTarget>? = null
        val base = port(mutableListOf()) { jobs.toList() }
        openList(object : TypedChatPort by base {
            override suspend fun deliveryTargets() = places
        })
        compose.onNodeWithText("Disk check").performClick()
        compose.onNodeWithText(KargaAutomationCopy.DELIVERS_TO).performClick()
        compose.onNodeWithText(KargaAutomationCopy.DELIVERY_UNREAD).assertIsDisplayed()

        places = emptyList() // the answer of a karga-core without the route
        compose.onNodeWithText(KargaAutomationCopy.DELIVERS_TO).performClick()
        compose.onNodeWithText(KargaAutomationCopy.DELIVERY_OLD).assertIsDisplayed()

        places = listOf(com.karga.android.ui.chat.DeliveryTarget("telegram", "Telegram", ready = true))
        compose.onNodeWithText(KargaAutomationCopy.DELIVERS_TO).performClick()
        compose.onNodeWithText("Where should it report?").assertIsDisplayed()
    }

    @Test
    fun `leaving an unconfirmed save brings the list up to date, because the banner sends the user there`() {
        val jobs = mutableListOf(AutomationJob("j1", "Disk check", "every friday 17:00", "p", true, false, null, null, null, null))
        val fetches = mutableListOf<String>()
        connection.value = ConnectionNote.Online
        openList(portThatNeverConfirms(jobs, fetches))
        compose.onNodeWithText("Disk check").assertIsDisplayed()
        assertEquals(listOf("list"), fetches)

        compose.onNodeWithText("New automation").performClick()
        compose.onNodeWithContentDescription("Name").performTextInput("Sunset draft")
        compose.onNodeWithContentDescription("Instructions").performTextInput("Say good evening")
        compose.onNodeWithText("Continue").performClick()
        compose.onNodeWithText("Review schedule").performClick()
        compose.onNodeWithText("Save automation").performClick()
        compose.onNodeWithText(KargaCreateCopy.UNCONFIRMED, substring = true).assertIsDisplayed()
        assertEquals("the reply was lost, the job exists", listOf("list", "add"), fetches)

        compose.onNodeWithText("Back to automations").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(androidx.compose.ui.test.hasText("Sunset draft")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Sunset draft").assertIsDisplayed()
        assertEquals("the list was read again on the way back", listOf("list", "add", "list"), fetches)
    }
}
