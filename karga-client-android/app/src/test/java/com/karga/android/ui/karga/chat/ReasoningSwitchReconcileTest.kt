package com.karga.android.ui.karga.chat

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.theme.KargaTokenColors
import com.karga.android.ui.chat.ChatListRead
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
import com.karga.android.debug.KargaChatRoutePreview

/**
 * "Show reasoning in chat" on a connection that times out (V, 2026-12-02). The switch is this phone's intent; the
 * server confirms it. A toggle that got no answer used to wait up to 15 s for the socket and 30 s for the reply, then
 * snap back and say Hermes had not changed the display — even when it had. Now: no answer keeps the switch where it
 * was put, says nothing, and is sent again when the connection is back; only a refusal puts it back; a read that
 * began before a tap cannot overwrite it.
 *
 * The effort pick in the same sheet (K74, V 2026-12-02) goes its own way: Hermes' own `/reasoning`, scoped to the chat,
 * never a model switch; the sheet stays open and the segment settles on the answer; a refusal is said in the sheet;
 * a lost answer is never replayed. A model pick carries the chat's level over.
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
        var switchAnswer: (String) -> ModelSwitch? = { ModelSwitch.Switched(it, deferred = false) }

        /** The chat's reasoning level as Hermes holds it (K74); a pick Hermes takes writes it, as Hermes does. */
        var level: String? = "medium"
        var levelFails = false
        val effortSets = mutableListOf<String>()
        var effortAnswer: () -> SettingResult = { SettingResult.Taken }
        var effortReads = 0
        /** An effort read waits here when set, and answers the value it saw when it began. */
        var effortGate: CompletableDeferred<Unit>? = null

        override fun send(text: String) = emptyFlow<TypedChatUpdate>()
        override suspend fun chats() = ChatListRead.Rows(emptyList<ChatSummary>())
        override fun connection(): Flow<ConnectionNote> = note
        override suspend fun showReasoning(): Boolean { reads++; val seen = server; readGate?.await(); return seen }
        override suspend fun setShowReasoning(show: Boolean): SettingResult {
            sets += show
            val result = answer()
            // as Hermes: a taken set is written before it answers, so a read after it sees the new value
            if (result == SettingResult.Taken) server = show
            return result
        }
        override suspend fun reasoningEffort(): String? {
            effortReads++
            val seen = level
            effortGate?.await()
            return if (levelFails) null else seen
        }
        override suspend fun setReasoningEffort(effort: String): SettingResult {
            effortSets += effort
            val result = effortAnswer()
            if (result == SettingResult.Taken) level = effort
            return result
        }
        override suspend fun modelChoices() = ModelChoices(
            current = MODEL, provider = SLUG,
            rows = listOf(ModelChoiceRow(MODEL, SLUG, PROVIDER), ModelChoiceRow(OTHER, SLUG, PROVIDER)),
            providers = listOf(ModelChoiceProvider(SLUG, PROVIDER, listOf(MODEL, OTHER), isCurrent = true)),
        )
        override suspend fun switchModel(model: String, providerSlug: String, effort: String?, confirm: Boolean): ModelSwitch? {
            switches += "$model/$effort"
            return switchAnswer(model)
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
        compose.setContent { KargaChatRoutePreview(live, dictationOn = false, serverHost = "studio") }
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
    private fun segment(level: String) = compose.onNodeWithText(level)
    private fun awaitSegment(level: String) = compose.waitUntil(5_000) { compose.onAllNodesWithText(level).fetchSemanticsNodes().isNotEmpty() }
    private fun awaitNotice() = compose.waitUntil(5_000) { compose.onAllNodesWithTag(KARGA_EFFORT_NOTICE_TAG).fetchSemanticsNodes().isNotEmpty() }
    /** The model in use opens its provider; the other model there is one tap. */
    private fun pickOtherModel() {
        compose.onNodeWithText(MODEL).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(OTHER).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(OTHER).performClick()
    }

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

    // ── the effort pick (K74): Hermes' own /reasoning, scoped to the chat; the sheet stays open ──────────────────

    @Test
    fun `an effort pick is scoped to the chat, settles on Hermes' answer, and leaves nothing in the transcript`() {
        openChat()
        openSheet()
        awaitSegment("Medium")
        segment("Medium").assertIsSelected()
        segment("High").performClick()
        compose.waitUntil(5_000) { port.effortSets.isNotEmpty() }
        compose.waitForIdle()
        assertEquals("Hermes' own session-scoped set, once", listOf("high"), port.effortSets)
        assertEquals("never a model switch", emptyList<String>(), port.switches)
        segment("High").assertIsSelected()
        compose.onNodeWithTag(KARGA_EFFORT_PENDING_TAG).assertDoesNotExist()
        // K54: the sheet stays open; K74: no line in the transcript and no toast
        compose.onNodeWithText(KargaModelCopy.TITLE).assertIsDisplayed()
        compose.onNodeWithText("Reasoning effort set to high", substring = true).assertDoesNotExist()
        compose.onAllNodesWithText(KargaModelCopy.EFFORT_FAILED).assertCountEquals(0)
    }

    @Test
    fun `an effort pick Hermes refuses keeps the old level and says so in the sheet, with no toast`() {
        port.effortAnswer = { SettingResult.Refused }
        openChat()
        openSheet()
        awaitSegment("Medium")
        segment("High").performClick()
        awaitNotice()
        compose.waitForIdle()
        assertEquals(listOf("high"), port.effortSets)
        segment("Medium").assertIsSelected()
        segment("High").assertIsNotSelected()
        compose.onNodeWithTag(KARGA_EFFORT_PENDING_TAG).assertDoesNotExist()
        compose.onNodeWithText(KargaModelCopy.EFFORT_FAILED).assertIsDisplayed()
        // the sheet's line is the only place the words stand: no toast rose over the chat
        compose.onAllNodesWithText(KargaModelCopy.EFFORT_FAILED).assertCountEquals(1)
    }

    @Test
    fun `an effort pick that gets no answer is not sent again, and the server's value settles it`() {
        port.effortAnswer = { SettingResult.Unconfirmed }
        openChat()
        openSheet()
        awaitSegment("Medium")
        segment("High").performClick()
        awaitNotice()
        compose.waitForIdle()
        assertEquals("sent once", listOf("high"), port.effortSets)
        // the level is read again after the lost answer, and the server's value settles the segment
        segment("Medium").assertIsSelected()
        compose.onNodeWithTag(KARGA_EFFORT_PENDING_TAG).assertDoesNotExist()

        port.effortAnswer = { SettingResult.Taken }
        reconnect()

        assertEquals("never replayed", listOf("high"), port.effortSets)
        segment("Medium").assertIsSelected()
    }

    @Test
    fun `a model pick carries the chat's level over, as Hermes' own model --reasoning does`() {
        // Hermes derives a switched model's reasoning from its config again; only a level that travels with the pick survives
        port.level = "high"
        openChat()
        openSheet()
        awaitSegment("High")
        segment("High").assertIsSelected()
        pickOtherModel()
        compose.waitUntil(5_000) { port.switches.isNotEmpty() }
        compose.waitForIdle()
        assertEquals(listOf("$OTHER/high"), port.switches)
        assertEquals("the level was not sent on its own", emptyList<String>(), port.effortSets)
        // the sheet stays open: the check moved and the level stayed
        compose.onNodeWithText(OTHER).assertIsSelected()
        segment("High").assertIsSelected()
    }

    @Test
    fun `a model pick goes alone while no level is known, or when the chat's level is not one of Hermes' words`() {
        port.level = null
        openChat()
        openSheet()
        pickOtherModel()
        compose.waitUntil(5_000) { port.switches.isNotEmpty() }
        assertEquals("nothing known: the model alone", listOf("$OTHER/null"), port.switches)
    }

    @Test
    fun `a model pick goes alone when the chat's level is a word Hermes' model --reasoning refuses`() {
        // a bespoke tier a provider's config names: Hermes would refuse the whole switch for it
        port.level = "thinking"
        openChat()
        openSheet()
        pickOtherModel()
        compose.waitUntil(5_000) { port.switches.isNotEmpty() }
        assertEquals(listOf("$OTHER/null"), port.switches)
    }

    @Test
    fun `the sheet shows the last known level at once, and the read refreshes it`() {
        openChat() // the chat's first read answers medium
        compose.waitForIdle()
        port.level = "high"
        port.effortGate = CompletableDeferred() // the sheet's own read waits

        openSheet()
        awaitSegment("Medium")
        segment("Medium").assertIsSelected() // at once, from the last known value

        port.effortGate!!.complete(Unit)
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("High") and isSelected()).fetchSemanticsNodes().isNotEmpty() }
        segment("High").assertIsSelected()
    }

    @Test
    fun `a read that brings nothing keeps the last known level`() {
        openChat()
        openSheet()
        awaitSegment("Medium")
        val readsBefore = port.effortReads
        port.levelFails = true

        reconnect()

        compose.waitForIdle()
        assertTrue("read again when the connection returned", port.effortReads > readsBefore)
        segment("Medium").assertIsSelected()
    }

    private companion object {
        const val MODEL = "glm-4.6"
        const val OTHER = "glm-4.7"
        const val SLUG = "zai"
        const val PROVIDER = "Z.ai"
        fun prefs() = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences(KARGA_CHAT_PREFS, Context.MODE_PRIVATE)
    }
}
