package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.karga.android.audio.VoiceCapture
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SttSettings
import com.karga.android.notify.NoticeOpen
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.karga.android.debug.KargaChatRoutePreview

/**
 * A tapped notice opens what it announced (BL-14), through the real route: the request waits for what it needs and
 * is taken once, over a reply that runs elsewhere; the newest tap wins; a consumed request opens nothing again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class NoticeOpenRouteTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun reset() {
        scope.cancel()
    }

    /** The chats the route asked for, in order; a reply runs while [running] is set. */
    private class Port : TypedChatPort {
        /** The stored id of the chat on screen, as the port knows it for one a launch restored or the phone started. */
        var stored: String? = null
        override fun storedChat(): String? = stored

        val opened = mutableListOf<String>()
        var running = false

        override fun send(text: String): Flow<TypedChatUpdate> =
            if (running) flow { emit(TypedChatUpdate.Reply("working")); awaitCancellation() } else emptyFlow()

        override suspend fun chats(): ChatListRead = ChatListRead.Rows(listOf(ChatSummary(id = "other-chat", title = "Other chat", startedAt = 1.0)))

        override suspend fun openChat(id: String): ChatOpen {
            opened += id
            return ChatOpen.Opened(listOf(TypedChatTurn(prompt = "Hi", reply = "Hello", status = TypedChatTurn.Status.Complete)))
        }
    }

    /** The bots as the screens see them: the roster is the test's to give, late on a cold start; every switch is remembered. */
    private class Bots : KargaBotsPort by KargaBotsPort.None {
        override val ui = MutableStateFlow<KargaBotsUi?>(null)
        val switched = mutableListOf<String>()
        override fun switchTo(name: String, leavingChat: String?): String? {
            switched += name
            ui.value = ui.value?.copy(active = name)
            return null
        }
    }

    private fun roster(active: String, vararg bots: String, known: Boolean = true): KargaBotsUi {
        val rows = bots.map { KargaBotRow(name = it, isDefault = it == bots.first()) }
        return KargaBotsUi(server = "studio", active = active, rail = rows, all = rows, rosterKnown = known)
    }

    /** The request as the runtime keeps it, and what the runtime is told: null when it was taken or dropped. */
    private val open = MutableStateFlow<NoticeOpen?>(null)

    private fun show(port: Port, bots: Bots): KargaLiveChat {
        val live = KargaLiveChat(scope, SttController(mic(), StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, port)
        compose.setContent {
            KargaChatRoutePreview(live, dictationOn = false, serverHost = "studio", bots = bots, noticeOpen = open, onNoticeOpened = { taken -> open.compareAndSet(taken, null) })
        }
        compose.waitForIdle()
        return live
    }

    @Test
    fun `a tap on a cold start waits for the roster, then opens the chat it announced`() {
        val port = Port()
        val bots = Bots()
        show(port, bots)
        // the notice named ops; the server has not named its bots yet
        open.value = NoticeOpen(bot = "ops", storedId = "stored-9")
        compose.waitForIdle()
        assertEquals("nothing can open before the bot is known", emptyList<String>(), port.opened)
        assertEquals("and the request is not consumed", NoticeOpen("ops", "stored-9"), open.value)
        bots.ui.value = roster("karga", "karga", "ops", known = false) // the profile stored at pairing stands in: still not the roster
        compose.waitForIdle()
        assertEquals("a bot the roster does not know yet is not a bot that is gone", emptyList<String>(), port.opened)
        bots.ui.value = roster("karga", "karga", "ops")
        compose.waitForIdle()
        assertEquals("the tap is not lost: ops's chat opens once the roster is there", listOf("stored-9"), port.opened)
        assertEquals(listOf("ops"), bots.switched)
        assertNull("taken once", open.value)
    }

    @Test
    fun `a tap while the app is warm opens the chat at once`() {
        val port = Port()
        val bots = Bots().apply { ui.value = roster("karga", "karga", "ops") }
        show(port, bots)
        open.value = NoticeOpen(bot = "ops", storedId = "stored-9")
        compose.waitForIdle()
        assertEquals(listOf("stored-9"), port.opened)
        assertEquals(listOf("ops"), bots.switched)
        assertNull(open.value)
    }

    @Test
    fun `a tap opens its chat over a reply that runs in another chat`() {
        val port = Port().apply { running = true }
        val bots = Bots().apply { ui.value = roster("karga", "karga") }
        val live = show(port, bots)
        // a reply runs in the chat on screen
        live.chat.edit("hello")
        live.chat.send()
        compose.waitForIdle()
        assertEquals("a reply runs in the chat on screen", TypedChatTurn.Status.Sending, live.chat.state.value.turns.last().status)
        open.value = NoticeOpen(bot = "karga", storedId = "stored-9")
        compose.waitForIdle()
        assertEquals("the announced chat opens over the running reply", listOf("stored-9"), port.opened)
    }

    @Test
    fun `two notices tapped in turn - the second tap is the one that opens`() {
        val port = Port()
        val bots = Bots()
        show(port, bots)
        open.value = NoticeOpen(bot = "ops", storedId = "stored-1")
        open.value = NoticeOpen(bot = "dev", storedId = "stored-2")
        compose.waitForIdle()
        bots.ui.value = roster("karga", "karga", "ops", "dev")
        compose.waitForIdle()
        assertEquals("the newest tap wins", listOf("stored-2"), port.opened)
        assertEquals(listOf("dev"), bots.switched)
    }

    @Test
    fun `a bot the roster does not have goes with no effect`() {
        val port = Port()
        val bots = Bots().apply { ui.value = roster("karga", "karga") }
        show(port, bots)
        open.value = NoticeOpen(bot = "ops", storedId = "stored-9")
        compose.waitForIdle()
        assertEquals(emptyList<String>(), port.opened)
        assertEquals(emptyList<String>(), bots.switched)
        assertNull("the request is over", open.value)
    }

    @Test
    fun `a consumed request does not open again after a recreate`() {
        val port = Port()
        val bots = Bots().apply { ui.value = roster("karga", "karga") }
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            val live = KargaLiveChat(scope, SttController(mic(), StubEngine(), scope, hasMicrophonePermission = { false }), { SttSettings() }, port)
            KargaChatRoutePreview(live, dictationOn = false, serverHost = "studio", bots = bots, noticeOpen = open, onNoticeOpened = { taken -> open.compareAndSet(taken, null) })
        }
        compose.waitForIdle()
        open.value = NoticeOpen(bot = "karga", storedId = "stored-9")
        compose.waitForIdle()
        assertEquals(listOf("stored-9"), port.opened)
        assertNull("consumed", open.value)
        // a rotation: the route is composed again, with its saved state, and collects the request again
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertEquals("nothing opens twice", listOf("stored-9"), port.opened)
    }

    @Test
    fun `the chat on screen already is not read again, but the drawer closes over it`() {
        val port = Port()
        val bots = Bots().apply { ui.value = roster("karga", "karga") }
        val live = show(port, bots)
        live.chat.openChat("stored-9")
        compose.waitForIdle()
        assertEquals(listOf("stored-9"), port.opened)
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("New chat").assertIsDisplayed()
        open.value = NoticeOpen(bot = "karga", storedId = "stored-9")
        compose.waitForIdle()
        assertEquals("not read again", listOf("stored-9"), port.opened)
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("New chat")).fetchSemanticsNodes().isEmpty() }
        assertNull(open.value)
    }

    @Test
    fun `the chat this phone started, on screen without an open, is not read again either`() {
        val port = Port().apply { stored = "stored-9" }
        val bots = Bots().apply { ui.value = roster("karga", "karga") }
        show(port, bots)
        open.value = NoticeOpen(bot = "karga", storedId = "stored-9")
        compose.waitForIdle()
        assertEquals("not read again", emptyList<String>(), port.opened)
        assertNull(open.value)
        open.value = NoticeOpen(bot = "karga", storedId = "stored-2")
        compose.waitForIdle()
        assertEquals("another chat opens", listOf("stored-2"), port.opened)
    }

    @Test
    fun `a tap for the chat on screen already closes the sheet over it`() {
        val port = Port()
        val bots = Bots().apply { ui.value = roster("karga", "karga") }
        val live = show(port, bots)
        live.chat.openChat("stored-9")
        compose.waitForIdle()
        compose.onNodeWithText(com.karga.android.ui.karga.kit.KARGA_NOT_SHARED).performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Model").fetchSemanticsNodes().isNotEmpty() }
        open.value = NoticeOpen(bot = "karga", storedId = "stored-9")
        compose.waitForIdle()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Model").fetchSemanticsNodes().isEmpty() }
        assertEquals("not read again", listOf("stored-9"), port.opened)
    }

    @Test
    fun `a notice that names no bot opens its chat in the default bot's`() {
        val port = Port()
        val bots = Bots().apply { ui.value = roster("ops", "karga", "ops") }
        show(port, bots)
        // a scheduled job's result: the Bot Chat is the default bot's
        open.value = NoticeOpen(bot = null, storedId = "bot-chat")
        compose.waitForIdle()
        assertEquals(listOf("bot-chat"), port.opened)
        assertEquals("back to the default bot first", listOf("karga"), bots.switched)
    }

    @Test
    fun `a request that waits is dropped when the person opens a chat themselves`() {
        val port = Port()
        val bots = Bots()
        show(port, bots)
        open.value = NoticeOpen(bot = "ops", storedId = "stored-9")
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("Other chat").performClick()
        compose.waitForIdle()
        assertEquals("the person's chat opens", listOf("other-chat"), port.opened)
        assertNull("the waiting request is dropped", open.value)
        bots.ui.value = roster("karga", "karga", "ops")
        compose.waitForIdle()
        assertEquals("and nothing opens over the person's chat once the roster is there", listOf("other-chat"), port.opened)
    }

    private fun mic() = object : VoiceCapture {
        override val frames = emptyFlow<VoiceCapture.Frame>()
        override fun start() = Unit
        override fun stop() = Unit
    }
}
