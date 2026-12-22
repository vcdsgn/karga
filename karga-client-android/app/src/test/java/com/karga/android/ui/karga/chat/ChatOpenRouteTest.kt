package com.karga.android.ui.karga.chat

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import com.karga.android.ui.chat.WaitingMessage
import com.karga.android.ui.chat.keepWaiting
import com.karga.android.ui.chat.waitingKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A stored chat opening through the real route (BL-10): karga-dev #24 keeps what waits for the chat it was typed in,
 * and reads it back when the chat is on screen again. A chat on its way has nothing waiting of its own, so nothing is
 * kept for it until it is open: keeping its empty line removed what was kept for it before it was read back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ChatOpenRouteTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Before
    fun cleanPrefs() {
        prefs().edit().clear().commit()
    }

    @After
    fun reset() {
        scope.cancel()
        prefs().edit().clear().commit()
    }

    private fun prefs() = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences(KARGA_CHAT_PREFS, Context.MODE_PRIVATE)

    /** A stored chat opens when the test lets it. */
    private class Port : TypedChatPort {
        val opening = CompletableDeferred<ChatOpen>()

        override fun send(text: String): Flow<TypedChatUpdate> = emptyFlow()
        override suspend fun openChat(id: String): ChatOpen = opening.await()
    }

    @Test
    fun `what was kept for a chat is read back once it is open, and not removed while it loads`() {
        val port = Port()
        val mic = object : VoiceCapture {
            override val frames = emptyFlow<VoiceCapture.Frame>()
            override fun start() = Unit
            override fun stop() = Unit
        }
        val live = KargaLiveChat(scope, SttController(mic, StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, port)
        listOf(WaitingMessage("kept while away")).keepWaiting(prefs(), "stored-9")
        compose.setContent { KargaChatRoute(live, dictationOn = false, serverHost = "studio") }
        compose.waitForIdle()
        assertTrue("kept before the chat opens", prefs().contains(waitingKey("stored-9")))
        assertTrue(live.chat.state.value.waiting.isEmpty())

        live.chat.openChat("stored-9")
        compose.waitForIdle()
        assertTrue("the chat is on its way", live.chat.state.value.loadingChat)
        assertTrue(
            "what was kept for it stays while it loads: an empty line kept for it would remove it before it was read back",
            prefs().contains(waitingKey("stored-9")),
        )
        assertTrue("and nothing waits meanwhile", live.chat.state.value.waiting.isEmpty())

        // the chat is open: what was kept is read back, and goes at once, as nothing runs (karga-dev #24)
        port.opening.complete(ChatOpen.Opened(listOf(TypedChatTurn(prompt = "Hi", reply = "Hello", status = TypedChatTurn.Status.Complete))))
        compose.waitForIdle()
        assertEquals(listOf("Hi", "kept while away"), live.chat.state.value.turns.map { it.prompt })
        assertEquals(emptyList<WaitingMessage>(), live.chat.state.value.waiting)
    }
}
