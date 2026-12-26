package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.GOAL_BANNER
import com.karga.android.debug.FrameHostActivity
import com.karga.android.debug.SLASH_SCENE_CATALOG
import com.karga.android.debug.SLASH_SCENE_ITEMS
import com.karga.android.domain.SlashCommands
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.karga.android.debug.KargaChatRoutePreview

private const val GOAL_TITLE = "Nightly backups pass three nights in a row"
private val GOAL_LINE = "/goal $GOAL_TITLE"

/**
 * Slash commands through the real chat route, against a port that answers as Hermes does (F20.01–F20.04): what the
 * palette offers, what Send does with a half-typed name, a command, and a restart, and the goal banner.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class SlashFlowTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun reset() {
        scope.cancel()
    }

    /** Hermes' answers for the flow: the scenes' catalog, completions by name prefix, and a goal that starts a turn. */
    private class Port : TypedChatPort {
        val runs = mutableListOf<String>()
        val sent = mutableListOf<String>()
        var goalText: String? = null
        var reachable = true

        override fun send(text: String) = emptyFlow<TypedChatUpdate>().also { sent += text }

        override suspend fun chats() = ChatListRead.Rows(emptyList<ChatSummary>())

        override suspend fun commandCatalog(): KargaSlashCatalog = SLASH_SCENE_CATALOG

        /** As `complete.slash` answers: everything for "/", the name-prefix matches otherwise. */
        override suspend fun commandsFor(text: String): List<KargaCommand> {
            val prefix = text.drop(1).lowercase()
            return SLASH_SCENE_ITEMS.filter { prefix.isEmpty() || it.name.drop(1).startsWith(prefix) }
        }

        override suspend fun runCommand(typed: String): SlashCommands.Outcome? {
            if (!reachable) return null
            val command = typed.trim()
            runs += command
            return when (command) {
                GOAL_LINE -> SlashCommands.Outcome.SendPrompt(GOAL_LINE, "Work toward the goal: $GOAL_TITLE", "⊙ Goal set: $GOAL_TITLE")
                "/goal pause" -> SlashCommands.Outcome.Output("⏸ Goal paused: $GOAL_TITLE")
                "/goal resume" -> SlashCommands.Outcome.Output("▶ Goal resumed: $GOAL_TITLE")
                else -> SlashCommands.Outcome.Output("Hermes answered $typed")
            }
        }

        override suspend fun goalStatus(): String? = goalText
    }

    private fun show(port: Port) {
        val mic = object : VoiceCapture {
            override val frames = emptyFlow<VoiceCapture.Frame>()
            override fun start() = Unit
            override fun stop() = Unit
        }
        val live = KargaLiveChat(scope, SttController(mic, StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, port)
        compose.setContent { KargaChatRoutePreview(live, dictationOn = false, serverHost = "studio", serverProfile = "karga") }
    }

    private fun await(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun awaitGone(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isEmpty() }
    }

    private fun type(text: String) {
        compose.onNodeWithContentDescription("Ask anything").performTextInput(text)
    }

    private fun send() {
        compose.onNodeWithContentDescription("Send").performClick()
    }

    private fun assertDraft(text: String) {
        compose.onNode(hasSetTextAction()).assert(hasText(text))
    }

    @Test
    fun `F20 01 a lone slash offers what Hermes lets a chat run, and not what it keeps for its terminal`() {
        val port = Port()
        show(port)
        type("/")
        await("/goal")
        listOf("/goal", "/bg", "/btw", "/compress", "/title", "/model").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onNodeWithText("Set a standing goal Hermes works on across turns").assertIsDisplayed()
        // Karga's own buttons cover Retry, and a gateway restart is never a phone command
        compose.onAllNodesWithText("/retry").assertCountEquals(0)
        compose.onAllNodesWithText("/restart").assertCountEquals(0)
        assertTrue(port.runs.isEmpty())
    }

    @Test
    fun `F20 02 a partial command narrows the palette, and Send completes the name instead of running it`() {
        val port = Port()
        show(port)
        type("/")
        await("/goal")
        type("go")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("/bg").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("/goal").assertIsDisplayed()

        // DG6 §27: the half-typed name is completed, exactly as a tap does; the space closes the palette
        send()
        assertDraft("/goal ")
        awaitGone("/goal")
        assertTrue(port.runs.isEmpty())
        assertTrue(port.sent.isEmpty())
    }

    @Test
    fun `F20 03 F20 04 a typed goal runs on Hermes, and the bubble keeps the command and the banner offers Pause`() {
        val port = Port()
        show(port)
        type(GOAL_LINE)
        // a command followed by its argument shows no palette
        compose.onAllNodesWithText("Set a standing goal Hermes works on across turns").assertCountEquals(0)
        send()

        await(GOAL_BANNER)
        compose.onNodeWithText(GOAL_LINE).assertIsDisplayed()
        compose.onNodeWithText("Pause").assertIsDisplayed()
        // the goal's first turn adds no line above the composer
        compose.onAllNodesWithText("⊙ Goal set: $GOAL_TITLE").assertCountEquals(0)
        assertEquals(listOf(GOAL_LINE), port.runs)
        assertEquals(listOf("Work toward the goal: $GOAL_TITLE"), port.sent)
        assertDraft("")
    }

    @Test
    fun `Pause on the banner runs Hermes' goal pause, and the banner then offers Resume`() {
        val port = Port().apply { goalText = "⊙ Goal (active, 3/20 turns): $GOAL_TITLE" }
        show(port)
        await(GOAL_BANNER)

        compose.onNodeWithText("Pause").performClick()
        await("Resume")
        assertEquals(listOf("/goal pause"), port.runs)
        // Hermes' line is shown as it is, above the composer
        compose.onNodeWithText("⏸ Goal paused: $GOAL_TITLE").assertIsDisplayed()
        assertTrue(port.sent.isEmpty())
    }

    @Test
    fun `an answer that is only text is shown above the composer, and nothing is sent`() {
        val port = Port()
        show(port)
        type("/help ")
        send()
        await("Hermes answered /help")
        assertEquals(listOf("/help"), port.runs)
        assertTrue(port.sent.isEmpty())
    }

    @Test
    fun `model opens Karga's own sheet`() {
        val port = Port()
        show(port)
        type("/model")
        await("/model")
        send()
        await(KargaModelCopy.TITLE)
        assertTrue(port.runs.isEmpty())
    }

    @Test
    fun `a restart typed by hand never reaches Hermes`() {
        val port = Port()
        show(port)
        type("/restart")
        send()
        await("/restart is only available in the terminal interface.")
        assertTrue(port.runs.isEmpty())
        assertTrue(port.sent.isEmpty())
    }

    @Test
    fun `when Hermes cannot be asked the command stays in the composer`() {
        val port = Port().apply { reachable = false }
        show(port)
        type("/help")
        send()
        await(KargaSlashCopy.NOT_ASKED)
        assertDraft("/help")
        assertTrue(port.sent.isEmpty())
    }
}
