package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.debug.KargaChatRoutePreview
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.ContextCompression
import com.karga.android.ui.chat.ContextUsage
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BL-65: Compress conversation through the real route. The sheet closes, the compressing row stands where the
 * compressed row will until the answer, and a second tap meanwhile is not a second write; then the row of F21.04 with
 * what is known, or a word for how it ended. The chat left meanwhile shows neither.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class CompressRouteTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun reset() {
        scope.cancel()
    }

    /** The server over a port that answers the compression as the scene says: at once, or held until the test lets it go. */
    private open class Port : TypedChatPort {
        var compressions = 0
        var answer: ContextCompression = ContextCompression.Done(90_000, 30_000, null)
        /** When set, the compression is held until the test completes it. */
        var held: CompletableDeferred<ContextCompression>? = null
        /** The counters as the server answers them; the chat's before a compression, and a fifth of it after one. */
        var usage: ContextUsage = ContextUsage("glm-5.4", 90_000, 100_000, 90, 1)

        override fun send(text: String): Flow<TypedChatUpdate> = emptyFlow()

        override suspend fun contextUsage(): ContextUsage = usage

        override suspend fun compressContext(): ContextCompression {
            compressions++
            val result = held?.await() ?: answer
            if (result is ContextCompression.Done) usage = usage.copy(used = usage.used!! / 5, percent = usage.percent!! / 5, compressions = usage.compressions + 1)
            return result
        }

        override suspend fun chats() = com.karga.android.ui.chat.ChatListRead.Rows(listOf(ChatSummary(id = "other", title = "Other chat", startedAt = 1.0)))

        override suspend fun openChat(id: String): ChatOpen {
            return ChatOpen.Opened(listOf(TypedChatTurn(prompt = "Other prompt", reply = "Other reply", status = TypedChatTurn.Status.Complete)))
        }

        override suspend fun history(): ChatOpen =
            ChatOpen.Opened(listOf(TypedChatTurn(prompt = "Why did the nightly backup fail?", reply = "The disk was full.", status = TypedChatTurn.Status.Complete)))
    }

    private fun mic() = object : VoiceCapture {
        override val frames: Flow<VoiceCapture.Frame> = emptyFlow()
        override fun start() = Unit
        override fun stop() = Unit
    }

    private fun show(port: Port) {
        val live = KargaLiveChat(scope, SttController(mic(), StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, port)
        compose.setContent { KargaChatRoutePreview(live, dictationOn = false, serverHost = "192.0.2.10") }
        compose.waitForIdle()
    }

    /** Opens the context sheet from the banner and taps Compress conversation. */
    private fun compress() {
        compose.onNodeWithText(KargaContextCopy.DETAILS).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(KargaContextCopy.COMPRESS).performClick()
        compose.waitForIdle()
    }

    private fun menuThen(title: String) {
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(title).performClick()
        compose.waitForIdle()
    }

    @Test
    fun `Done leaves the compressed row with the counters before and after`() {
        val port = Port()
        show(port)
        compress()
        compose.onNodeWithText(KargaContextCopy.COMPRESSING).assertDoesNotExist()
        compose.onNodeWithText(KargaContextCopy.COMPRESSED).assertIsDisplayed()
        compose.onNodeWithText("90.0k → 30.0k tokens").assertIsDisplayed()
        compose.onAllNodesWithText(KargaContextCopy.COMPRESS_NOTE).assertCountEquals(0)
        assertEquals(1, port.compressions)
    }

    @Test
    fun `ninety percent shows the banner, Details opens the sheet, Compress runs, and the counters after it take the banner away`() {
        val port = Port().apply { answer = ContextCompression.Done(90_000, 18_000, null) }
        show(port)
        compose.onNodeWithText("Context is 90% full.").assertIsDisplayed()
        compose.onNodeWithText(KargaContextCopy.DETAILS).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("90% · 90.0k / 100.0k").assertIsDisplayed()
        compose.onNodeWithText(KargaContextCopy.COMPRESS).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(KargaContextCopy.COMPRESSED).assertIsDisplayed()
        compose.onNodeWithText("90.0k → 18.0k tokens").assertIsDisplayed()
        // the counters are read again after the answer: below eighty the banner goes
        compose.onAllNodesWithText("Context is 90% full.").assertCountEquals(0)
        compose.onAllNodesWithText("Context is 18% full.").assertCountEquals(0)
        assertEquals(1, port.compressions)
    }

    @Test
    fun `Done with nothing known says so and counts nothing`() {
        val port = Port().apply { answer = ContextCompression.Done(null, null, null) }
        show(port)
        compress()
        compose.onNodeWithText(KargaContextCopy.COMPRESSED).assertIsDisplayed()
        compose.onAllNodesWithText("tokens", substring = true).assertCountEquals(0)
    }

    @Test
    fun `nothing to compress says so`() {
        val port = Port().apply { answer = ContextCompression.Noop }
        show(port)
        compress()
        compose.onNodeWithText(KargaContextCopy.NOTHING_TO_COMPRESS).assertIsDisplayed()
        compose.onAllNodesWithText(KargaContextCopy.COMPRESSED).assertCountEquals(0)
    }

    @Test
    fun `a reply that runs says so`() {
        val port = Port().apply { answer = ContextCompression.Busy }
        show(port)
        compress()
        compose.onNodeWithText(KargaContextCopy.BUSY).assertIsDisplayed()
    }

    @Test
    fun `a failed summary says what Hermes said`() {
        val port = Port().apply { answer = ContextCompression.Failed("Compression aborted: 41 messages preserved") }
        show(port)
        compress()
        compose.onNodeWithText("Compression aborted: 41 messages preserved").assertIsDisplayed()
    }

    @Test
    fun `a failure without words says Hermes could not compress`() {
        val port = Port().apply { answer = ContextCompression.Failed(null) }
        show(port)
        compress()
        compose.onNodeWithText(KargaContextCopy.COULD_NOT_COMPRESS).assertIsDisplayed()
    }

    @Test
    fun `an answer that did not come says the compression is not confirmed`() {
        val port = Port().apply { answer = ContextCompression.Unconfirmed }
        show(port)
        compress()
        compose.onNodeWithText(KargaContextCopy.UNCONFIRMED).assertIsDisplayed()
        compose.onAllNodesWithText(KargaContextCopy.COMPRESSED).assertCountEquals(0)
    }

    @Test
    fun `while it runs the row stands without a turn count, and a second tap is not a second write`() {
        val port = Port().apply { held = CompletableDeferred() }
        show(port)
        compress()
        compose.onNodeWithText(KargaContextCopy.COMPRESSING).assertIsDisplayed()
        compose.onAllNodesWithText("older turns", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText(KargaContextCopy.COMPRESSED).assertCountEquals(0)
        assertEquals("the sheet closed", 0, compose.onAllNodesWithText(KargaContextCopy.COMPRESS).fetchSemanticsNodes().size)
        // a second tap meanwhile: the sheet is opened again, and its Compress is answered by the write under way
        compress()
        compose.waitForIdle()
        assertEquals("the screen asks once: the second tap is not a second write", 1, port.compressions)
        compose.onNodeWithText(KargaContextCopy.COMPRESSING).assertIsDisplayed()
        port.held!!.complete(ContextCompression.Done(90_000, 30_000, null))
        compose.waitForIdle()
        compose.onNodeWithText(KargaContextCopy.COMPRESSED).assertIsDisplayed()
        assertEquals(1, port.compressions)
    }

    @Test
    fun `leaving the chat meanwhile takes the row off, and the answer lands nowhere on the new chat`() {
        val port = Port().apply { held = CompletableDeferred() }
        show(port)
        compress()
        compose.onNodeWithText(KargaContextCopy.COMPRESSING).assertIsDisplayed()
        menuThen("Other chat")
        compose.waitForIdle()
        compose.onAllNodesWithText(KargaContextCopy.COMPRESSING).assertCountEquals(0)
        compose.onNodeWithText("Other prompt").assertIsDisplayed()
        port.held!!.complete(ContextCompression.Done(90_000, 30_000, null))
        compose.waitForIdle()
        compose.onAllNodesWithText(KargaContextCopy.COMPRESSED).assertCountEquals(0)
        assertEquals("nothing is started again on the chat come to", 1, port.compressions)
    }

    @Test
    fun `a message sent meanwhile goes the ordinary road`() {
        val sent = mutableListOf<String>()
        val port = object : Port() {
            override fun send(text: String): Flow<com.karga.android.ui.chat.TypedChatUpdate> {
                sent += text
                return kotlinx.coroutines.flow.flowOf(com.karga.android.ui.chat.TypedChatUpdate.Complete)
            }
        }.apply { held = CompletableDeferred() }
        show(port)
        compress()
        compose.onNodeWithText(KargaContextCopy.COMPRESSING).assertIsDisplayed()
        compose.onNodeWithText(com.karga.android.ui.karga.chat.KargaChatCopy.ASK).performClick()
        compose.onNodeWithText(com.karga.android.ui.karga.chat.KargaChatCopy.ASK).performTextInput("and then?")
        compose.onNode(hasText(com.karga.android.ui.karga.chat.KargaChatCopy.SEND) or hasContentDescription(com.karga.android.ui.karga.chat.KargaChatCopy.SEND)).performClick()
        compose.waitForIdle()
        assertEquals(listOf("and then?"), sent)
        compose.onNodeWithText(KargaContextCopy.COMPRESSING).assertIsDisplayed()
    }
}
