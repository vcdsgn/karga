package com.karga.android.ui.karga.chat

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.ConnectionNote
import com.karga.android.ui.chat.ModelChoiceProvider
import com.karga.android.ui.chat.ModelChoiceRow
import com.karga.android.ui.chat.ModelChoices
import com.karga.android.ui.chat.ModelSwitch
import com.karga.android.ui.chat.SettingResult
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * "Show reasoning in chat" on a connection that times out (V, 2026-12-02). The switch is this phone's intent; the
 * server confirms it. A toggle that got no answer used to wait up to 15 s for the socket and 30 s for the reply, then
 * snap back and say Hermes had not changed the display — even when it had. Now: no answer keeps the switch where it
 * was put, says nothing, and is sent again when the connection is back; only a refusal puts it back; a read that
 * began before a tap cannot overwrite it. The effort pick in the same sheet follows the same rule.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class ReasoningSwitchReconcileTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Before fun cleanPrefs() { prefs().edit().clear().commit() }
    @After fun reset() { scope.cancel(); prefs().edit().clear().commit(); KargaTokenColors.select(light = false) }

    private class Port : TypedChatPort {
        val note = MutableStateFlow(ConnectionNote.Online)
        /** What the server streams reasoning as; a read answers the value it saw when it began. */
        var server = true
        var reads = 0
        /** A read waits here when set: the slow read a test releases after a tap. */
        var readGate: CompletableDeferred<Unit>? = null
        val sets = mutableListOf<Boolean>()
        var answer: () -> SettingResult = { SettingResult.Taken }
        val switches = mutableListOf<String>()
        var switchAnswer: () -> ModelSwitch? = { ModelSwitch.Switched(MODEL, deferred = false) }

        override fun send(text: String) = emptyFlow<TypedChatUpdate>()
        override suspend fun chats() = emptyList<ChatSummary>()
        override fun connection(): Flow<ConnectionNote> = note
        override suspend fun showReasoning(): Boolean { reads++; val seen = server; readGate?.await(); return seen }
        override suspend fun setShowReasoning(show: Boolean): SettingResult {
            sets += show
            val result = answer()
            // as Hermes: a taken set is written before it answers, so a read after it sees the new value
            if (result == SettingResult.Taken) server = show
            return result
        }
        override suspend fun modelChoices() = ModelChoices(
            current = MODEL, provider = SLUG,
            rows = listOf(ModelChoiceRow(MODEL, SLUG, PROVIDER)),
            providers = listOf(ModelChoiceProvider(SLUG, PROVIDER, listOf(MODEL), isCurrent = true)),
        )
        override suspend fun switchModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch? {
            switches += "$model/$effort"
            return switchAnswer()
        }
    }

    private val port = Port()
    private val mic = object : VoiceCapture {
        override val frames = emptyFlow<VoiceCapture.Frame>()
        override fun start() = Unit
        override fun stop() = Unit
    }

    private fun openChat() {
        val live = KargaLiveChat(scope, SttController(mic, StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, port)
        compose.setContent { KargaChatRoute(live, dictationOn = false, serverHost = "studio") }
        compose.waitForIdle()
    }
    private fun openSheet() = compose.onNodeWithText(topBarModelLabel(null, null)).performClick()
    private fun switchRow() = compose.onNodeWithText(KargaModelCopy.SHOW_REASONING)
    private fun reconnect() {
        port.note.value = ConnectionNote.Reconnecting
        compose.waitForIdle()
        port.note.value = ConnectionNote.Online
        compose.waitForIdle()
    }
    private fun line(level: String) = compose.onNodeWithText(KargaModelCopy.effortSetLine(level))

    @Test
    fun `a toggle the server takes stays where it was put and saves the intent`() {
        openChat()
        openSheet()
        switchRow().assertIsOn()
        switchRow().performClick()
        switchRow().assertIsOff()
        assertEquals(listOf(false), port.sets)
        assertEquals(false, prefs().getBoolean(KARGA_SHOW_REASONING_KEY, true))
        assertFalse(prefs().getBoolean(KARGA_SHOW_REASONING_PENDING_KEY, true))
        compose.onNodeWithText(KargaModelCopy.REASONING_FAILED).assertDoesNotExist()
    }

    @Test
    fun `a toggle that gets no answer holds the switch, says nothing, and keeps the intent`() {
        port.answer = { SettingResult.Unconfirmed }
        openChat()
        openSheet()
        switchRow().performClick()
        switchRow().assertIsOff()
        assertEquals(listOf(false), port.sets)
        assertEquals(false, prefs().getBoolean(KARGA_SHOW_REASONING_KEY, true))
        assertTrue("the tap is kept as unconfirmed", prefs().getBoolean(KARGA_SHOW_REASONING_PENDING_KEY, false))
        compose.onNodeWithText(KargaModelCopy.REASONING_FAILED).assertDoesNotExist()
    }

    @Test
    fun `an unconfirmed toggle is sent again when the connection is back`() {
        port.answer = { SettingResult.Unconfirmed }
        openChat()
        openSheet()
        switchRow().performClick()
        assertEquals(listOf(false), port.sets)

        port.answer = { SettingResult.Taken }
        reconnect()

        assertEquals("once on the tap, once more when the connection returned", listOf(false, false), port.sets)
        assertFalse(prefs().getBoolean(KARGA_SHOW_REASONING_PENDING_KEY, true))
        switchRow().assertIsOff()
    }

    @Test
    fun `a toggle left unconfirmed by an earlier run is sent when the chat opens`() {
        prefs().edit().putBoolean(KARGA_SHOW_REASONING_KEY, false).putBoolean(KARGA_SHOW_REASONING_PENDING_KEY, true).commit()
        openChat()
        assertEquals("the kept intent goes out before anything is read", listOf(false), port.sets)
        assertFalse(prefs().getBoolean(KARGA_SHOW_REASONING_PENDING_KEY, true))
        openSheet()
        switchRow().assertIsOff()
    }

    @Test
    fun `only a refusal puts the switch back, with the word`() {
        port.answer = { SettingResult.Refused }
        openChat()
        openSheet()
        switchRow().assertIsOn()
        switchRow().performClick()
        switchRow().assertIsOn()
        assertEquals(listOf(false), port.sets)
        assertEquals("the intent is abandoned with the refusal", true, prefs().getBoolean(KARGA_SHOW_REASONING_KEY, false))
        assertFalse(prefs().getBoolean(KARGA_SHOW_REASONING_PENDING_KEY, true))
        compose.onNodeWithText(KargaModelCopy.REASONING_FAILED).assertIsDisplayed()
    }

    @Test
    fun `a read that began before a tap cannot put the switch back`() {
        port.readGate = CompletableDeferred()
        openChat() // the chat's read of the switch now waits at the gate
        assertEquals(1, port.reads)
        openSheet()
        switchRow().performClick() // taken: the server is off from here on
        switchRow().assertIsOff()
        port.server = false

        port.readGate!!.complete(Unit) // the slow read answers what it saw before the tap: on
        compose.waitForIdle()

        switchRow().assertIsOff()
        assertEquals(false, prefs().getBoolean(KARGA_SHOW_REASONING_KEY, true))
    }

    @Test
    fun `a read after a tap still follows the server`() {
        openChat()
        openSheet()
        switchRow().performClick()
        switchRow().assertIsOff()
        port.server = true

        reconnect()

        assertTrue("the fresh read answers the server", port.reads >= 2)
        switchRow().assertIsOn()
        assertEquals(true, prefs().getBoolean(KARGA_SHOW_REASONING_KEY, false))
    }

    @Test
    fun `an effort pick that gets no answer keeps the level and its line, and is sent again when the connection is back`() {
        port.switchAnswer = { ModelSwitch.Unconfirmed }
        openChat()
        openSheet()
        compose.onNodeWithText("High").performClick()
        assertEquals(listOf("$MODEL/high"), port.switches)
        assertEquals("high", prefs().getString(KargaModelMenu.effortKey(SLUG, MODEL), null))
        line("high").assertIsDisplayed()
        compose.onNodeWithText(KargaModelCopy.EFFORT_FAILED).assertDoesNotExist()

        port.switchAnswer = { ModelSwitch.Switched(MODEL, deferred = false) }
        reconnect()

        assertEquals(listOf("$MODEL/high", "$MODEL/high"), port.switches)
        line("high").assertIsDisplayed()
    }

    @Test
    fun `an effort pick the server refuses puts the level and the line back, with the word`() {
        port.switchAnswer = { null }
        openChat()
        openSheet()
        compose.onNodeWithText("High").performClick()
        assertEquals(null, prefs().getString(KargaModelMenu.effortKey(SLUG, MODEL), null))
        line("high").assertDoesNotExist()
        compose.onNodeWithText(KargaModelCopy.EFFORT_FAILED).assertIsDisplayed()
    }

    @Test
    fun `an effort pick refused when the connection returns retracts the line without a word`() {
        port.switchAnswer = { ModelSwitch.Unconfirmed }
        openChat()
        openSheet()
        compose.onNodeWithText("High").performClick()
        line("high").assertIsDisplayed()

        port.switchAnswer = { null }
        reconnect()

        assertEquals("sent once more when the connection returned", listOf("$MODEL/high", "$MODEL/high"), port.switches)
        line("high").assertDoesNotExist()
        assertEquals(null, prefs().getString(KargaModelMenu.effortKey(SLUG, MODEL), null))
        compose.onNodeWithText(KargaModelCopy.EFFORT_FAILED).assertDoesNotExist()
    }

    private companion object {
        const val MODEL = "glm-4.6"
        const val SLUG = "zai"
        const val PROVIDER = "Z.ai"
        fun prefs() = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences(KARGA_CHAT_PREFS, Context.MODE_PRIVATE)
    }
}
