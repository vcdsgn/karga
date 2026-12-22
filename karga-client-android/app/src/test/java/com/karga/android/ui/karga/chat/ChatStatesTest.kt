package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import com.karga.android.debug.FrameHostActivity
import com.karga.android.ui.chat.KargaChatScreen
import com.karga.android.ui.chat.ToolCall
import com.karga.android.ui.chat.TurnReasoning
import com.karga.android.ui.chat.TypedChatState
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.WaitingMessage
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Flow 06 states F06.01–F06.05 (F06.06 is covered by ChatFramesTest): what shows, and what is hidden. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ChatStatesTest {

    @get:Rule
    val compose = createAndroidComposeRule<FrameHostActivity>()

    private val suggestions = listOf(KargaSuggestion("Check my server", "disk, services, backups"))
    private val question = "Why did the nightly backup fail?"

    private fun screen(state: TypedChatState, dictationOn: Boolean, openFailed: Boolean = false, onRetryOpen: () -> Unit = {}) {
        compose.setContent {
            KargaChatScreen(
                state = state, model = "Sonnet 4.5", subtitle = "studio · karga", suggestions = suggestions,
                dictationOn = dictationOn, onDraftChange = {}, onSend = {}, onNewChat = {}, onMenu = {},
                onModel = {}, onSuggestion = {}, onAttach = {}, onDictate = {}, onStop = {},
                openFailed = openFailed, onRetryOpen = onRetryOpen,
            )
        }
    }

    private fun save(name: String) {
        compose.waitForIdle()
        val bitmap: Bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("karga.render.dir") ?: "/tmp/karga-f01")
        dir.mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun `F06 01 home state`() {
        screen(TypedChatState(), dictationOn = true)
        compose.onNodeWithTag(KARGA_GREETING_TAG).assertIsDisplayed()
        compose.onNodeWithContentDescription("Dictate").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send").assertDoesNotExist()
        save("F06.01-chat-home-dictation")
    }

    @Test
    fun `F06 02 typing state`() {
        screen(TypedChatState(draft = question), dictationOn = true)
        compose.onNodeWithTag(KARGA_GREETING_TAG).assertIsDisplayed()
        compose.onNodeWithText("Check my server").assertDoesNotExist()
        compose.onNodeWithContentDescription("Dictate").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send").assertIsDisplayed()
        save("F06.02-chat-typing")
    }

    /** BL-08: a stored chat on its way (the connection not up yet, or the rows not read) shows placeholders, never the greeting. */
    @Test
    fun `a stored chat on its way shows placeholders, not the greeting`() {
        screen(TypedChatState(loadingChat = true), dictationOn = true)
        compose.onNodeWithTag(KARGA_GREETING_TAG).assertDoesNotExist()
        compose.onNodeWithText(suggestions[0].title).assertDoesNotExist()
        compose.onNodeWithText(KargaChatCopy.CHAT_NOT_OPENED).assertDoesNotExist()
    }

    /** BL-10: a message sent while the stored chat on screen was on its way waits under the placeholders, seen, as under a running reply. */
    @Test
    fun `a stored chat on its way shows what was sent meanwhile`() {
        screen(TypedChatState(loadingChat = true, waiting = listOf(WaitingMessage("sent meanwhile"), WaitingMessage("and this"))), dictationOn = true)
        compose.onNodeWithText("sent meanwhile").assertIsDisplayed()
        compose.onNodeWithText("and this").assertIsDisplayed()
        compose.onNodeWithTag(KARGA_GREETING_TAG).assertDoesNotExist()
    }

    /** BL-10: a chat that could not be opened leaves the chat before, with a banner above the composer whose Retry opens it again. */
    @Test
    fun `a chat that could not be opened says so above the composer, with Retry`() {
        var retried = 0
        screen(TypedChatState(openFailed = true), dictationOn = true, openFailed = true, onRetryOpen = { retried++ })
        compose.onNodeWithText(KargaChatCopy.CHAT_NOT_OPENED).assertIsDisplayed()
        compose.onNodeWithText(KargaChatCopy.RETRY).assertIsDisplayed().performClick()
        org.junit.Assert.assertEquals("Retry opens the chat again", 1, retried)
        compose.onNodeWithTag(KARGA_GREETING_TAG).assertIsDisplayed()
        save("F17-chat-not-opened")
    }

    @Test
    fun `F06 03 thinking state`() {
        screen(TypedChatState(turns = listOf(TypedChatTurn(question, status = TypedChatTurn.Status.Sending))), dictationOn = true)
        compose.onNodeWithContentDescription("Thinking").assertIsDisplayed()
        compose.onNodeWithText(KargaChatCopy.QUEUE_A_MESSAGE).assertIsDisplayed()
        compose.onNodeWithContentDescription("Stop").assertIsDisplayed()
        compose.onNodeWithContentDescription("Copy").assertDoesNotExist()
        save("F06.03-chat-thinking")
    }

    @Test
    fun `F06 04 working state`() {
        val turn = TypedChatTurn(
            question,
            status = TypedChatTurn.Status.Sending,
            reasoning = TurnReasoning("Thinking"),
            tools = listOf(
                ToolCall(ToolCall.Kind.File, "Read log", "/var/log/backup/nightly.log", running = false),
                ToolCall(ToolCall.Kind.Terminal, "Running command", "df -h /var/backups", running = true),
            ),
        )
        screen(TypedChatState(turns = listOf(turn)), dictationOn = true)
        compose.onNodeWithText("Thinking").assertIsDisplayed()
        compose.onNodeWithText("Read log").assertIsDisplayed()
        compose.onNodeWithText("Running command").assertIsDisplayed()
        compose.onNodeWithContentDescription("Thinking").assertDoesNotExist()
        compose.onNodeWithContentDescription("Stop").assertIsDisplayed()
        save("F06.04-chat-working")
    }

    @Test
    fun `F06 05 streaming state`() {
        val turn = TypedChatTurn(
            question,
            reply = "The backup stopped at 03:12: the disk was full. /var/backups is at 98%",
            status = TypedChatTurn.Status.Sending,
            reasoning = TurnReasoning("Thought for 6s", detail = "The job log ends with a full disk."),
            tools = listOf(
                ToolCall(ToolCall.Kind.File, "Read log", "/var/log/backup/nightly.log", running = false),
                ToolCall(ToolCall.Kind.Terminal, "Ran command", "df -h /var/backups", running = false),
            ),
        )
        screen(TypedChatState(turns = listOf(turn)), dictationOn = true)
        compose.onNodeWithText("Thought for 6s").assertIsDisplayed()
        compose.onNodeWithText("The backup stopped at 03:12: the disk was full. /var/backups is at 98%").assertIsDisplayed()
        compose.onNodeWithContentDescription("Copy").assertDoesNotExist()
        save("F06.05-chat-streaming")
    }
}
