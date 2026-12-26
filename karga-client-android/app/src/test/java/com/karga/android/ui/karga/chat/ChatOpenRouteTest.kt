package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import com.karga.android.ui.chat.HeldMessage
import com.karga.android.ui.chat.WaitingMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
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

/**
 * A stored chat opening through the real route (BL-10, BL-11): what waits is the outbox's, kept when it is typed, and
 * comes back when the chat is on screen again. A chat on its way has nothing waiting of its own, so what is typed
 * while it loads is not kept, and nothing is read back until it is open: reading back while it loads would bring the
 * kept line back before the chat that owns it is there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ChatOpenRouteTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun reset() {
        scope.cancel()
    }

    /** A stored chat opens when the test lets it; the outbox is the test's. */
    private class Port : TypedChatPort {
        val opening = CompletableDeferred<ChatOpen>()
        val kept = mutableListOf<WaitingMessage>()
        val dropped = mutableListOf<String>()
        val sent = mutableListOf<String>()

        /** A message that is answered at once; one that never is, while [answers] is false. */
        var answers = true

        override fun send(text: String): Flow<TypedChatUpdate> {
            sent += text
            return if (!answers) flow { awaitCancellation() } else flow {
                emit(TypedChatUpdate.Reply("ok"))
                emit(TypedChatUpdate.Complete)
            }
        }

        /** The stored chat's entries are the outbox's from when it is open; a launch's chat without a record has none here. */
        var opened = false

        override suspend fun openChat(id: String): ChatOpen = opening.await().also { opened = true }

        override suspend fun keep(message: WaitingMessage) {
            kept -= kept.filter { it.id == message.id }
            kept += message
        }

        override suspend fun drop(id: String) {
            dropped += id
            kept -= kept.filter { it.id == id }
        }

        override suspend fun held(): List<HeldMessage> = if (opened) kept.map { HeldMessage(it, sent = false) } else emptyList()
    }

    @Test
    fun `what was kept for a chat comes back once it is open, not while it loads, and what was typed meanwhile is kept at once`() {
        val port = Port()
        val mic = object : VoiceCapture {
            override val frames = emptyFlow<VoiceCapture.Frame>()
            override fun start() = Unit
            override fun stop() = Unit
        }
        val live = KargaLiveChat(scope, SttController(mic, StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, port)
        port.kept += WaitingMessage("kept while away", id = "kept-1")
        compose.setContent { KargaChatRoutePreview(live, dictationOn = false, serverHost = "studio") }
        compose.waitForIdle()
        assertTrue("nothing waits before the chat opens", live.chat.state.value.waiting.isEmpty())

        live.chat.openChat("stored-9")
        compose.waitForIdle()
        assertTrue("the chat is on its way", live.chat.state.value.loadingChat)
        live.chat.edit("typed while it loads")
        live.chat.send()
        compose.waitForIdle()
        assertTrue("what was typed while it loads waits for it (BL-10), and is kept at once for the chat being opened (BL-11)", port.kept.any { it.text == "typed while it loads" })
        assertTrue("what was kept for it is not read back while it loads", live.chat.state.value.waiting.none { it.text == "kept while away" })

        // the chat is open: what was kept is read back, and goes at once, as nothing runs (karga-dev #24); what was typed
        // while it loaded is the screen's already, and is not doubled from the outbox
        port.opening.complete(ChatOpen.Opened(listOf(TypedChatTurn(prompt = "Hi", reply = "Hello", status = TypedChatTurn.Status.Complete))))
        compose.waitForIdle()
        assertEquals(listOf("Hi", "kept while away", "typed while it loads"), live.chat.state.value.turns.map { it.prompt })
        assertEquals(emptyList<WaitingMessage>(), live.chat.state.value.waiting)
        assertEquals("the one that was kept goes first, then what was typed while it loaded", listOf("kept while away", "typed while it loads"), port.sent)
    }

    @Test
    fun `what waits is the outbox's from the tap, and leaves it when it is taken back`() {
        val port = Port()
        val mic = object : VoiceCapture {
            override val frames = emptyFlow<VoiceCapture.Frame>()
            override fun start() = Unit
            override fun stop() = Unit
        }
        val live = KargaLiveChat(scope, SttController(mic, StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, port)
        compose.setContent { KargaChatRoutePreview(live, dictationOn = false, serverHost = "studio") }
        compose.waitForIdle()
        port.answers = false
        live.chat.submit("hello", "hello")
        compose.waitForIdle()
        live.chat.edit("behind it")
        live.chat.send()
        compose.waitForIdle()
        val waiting = live.chat.state.value.waiting.single()
        assertEquals("behind it", waiting.text)
        assertTrue("kept with an identity of its own", waiting.id.isNotEmpty() && port.kept.any { it.id == waiting.id })

        live.chat.takeBack(0)
        compose.waitForIdle()
        assertEquals(emptyList<WaitingMessage>(), live.chat.state.value.waiting)
        assertEquals("behind it", live.chat.state.value.draft)
        assertEquals("its entry leaves the outbox: sent again, it is a new message", listOf(waiting.id), port.dropped)
    }
}
