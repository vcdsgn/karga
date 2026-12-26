package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.PaintTiming
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import kotlinx.coroutines.CompletableDeferred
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

/**
 * BL-30: the chat screen's frames through the real route. A line is written after the frame that holds the content,
 * never at its composition, and what it names is on screen when it is written.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class PaintFrameRouteTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun reset() {
        scope.cancel()
    }

    /** A stored chat opens when the test lets it; the launch restores an empty one (the port's default). */
    private class Port : TypedChatPort {
        val opening = CompletableDeferred<ChatOpen>()
        override fun send(text: String) = emptyFlow<TypedChatUpdate>()
        override suspend fun openChat(id: String): ChatOpen = opening.await()
    }

    private fun live(port: TypedChatPort): KargaLiveChat {
        val mic = object : VoiceCapture {
            override val frames = emptyFlow<VoiceCapture.Frame>()
            override fun start() = Unit
            override fun stop() = Unit
        }
        return KargaLiveChat(scope, SttController(mic, StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, port)
    }

    @Test
    fun `the composer, the restored chat and an opened chat are each logged after the frame that holds them`() {
        val port = Port()
        val live = live(port)
        var clock = 1_200L
        // each line, with the turns on screen as it was written
        val lines = mutableListOf<String>()
        val timing = PaintTiming(now = { clock }, processStart = 0L, line = { lines += "$it / ${live.chat.state.value.turns.size} on screen" })
        // the runtime's wiring: the controller tells, the route draws
        live.chat.opensTold = timing::told

        compose.setContent { KargaChatRoutePreview(live, dictationOn = false, serverHost = "example", paint = timing) }
        compose.waitForIdle()
        assertEquals(
            "the composer's frame, then the frame with the restored chat's greeting",
            listOf("composer 1200 / 0 on screen", "launch 1200 turns=0 / 0 on screen"),
            lines,
        )

        clock = 10_000L
        live.chat.openChat("stored-9")
        compose.waitForIdle()
        assertTrue("the chat is on its way", live.chat.state.value.loadingChat)
        assertEquals("the chat's placeholders are no chat: nothing yet", 2, lines.size)
        port.opening.complete(ChatOpen.Opened(listOf(TypedChatTurn(prompt = "Hi", reply = "Hello", status = TypedChatTurn.Status.Complete))))
        clock = 10_312L
        compose.waitForIdle()
        assertEquals(
            listOf("composer 1200 / 0 on screen", "launch 1200 turns=0 / 0 on screen", "open 312 turns=1 / 1 on screen"),
            lines,
        )
    }

    @Test
    fun `without a timing the route draws as before`() {
        val live = live(Port())
        compose.setContent { KargaChatRoutePreview(live, dictationOn = false, serverHost = "example") }
        compose.waitForIdle()
        live.chat.openChat("stored-9")
        compose.waitForIdle()
        assertTrue(live.chat.state.value.loadingChat)
    }
}
