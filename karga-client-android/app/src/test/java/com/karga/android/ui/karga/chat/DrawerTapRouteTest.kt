package com.karga.android.ui.karga.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.karga.android.audio.VoiceCapture
import com.karga.android.contract.Gateway
import com.karga.android.debug.FrameHostActivity
import com.karga.android.net.SentPicture
import com.karga.android.net.SttSettings
import com.karga.android.stt.SttController
import com.karga.android.stt.StubEngine
import com.karga.android.ui.chat.ChatDeleteResult
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.ChatListRead
import com.karga.android.ui.chat.ChatSummary
import com.karga.android.ui.chat.ContextUsage
import com.karga.android.ui.chat.HeldMessage
import com.karga.android.ui.chat.StagedAttachment
import com.karga.android.ui.chat.TypedChatPort
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import com.karga.android.ui.chat.WaitingMessage
import com.karga.android.ui.karga.demo.DemoChat
import com.karga.android.ui.karga.demo.KargaDemoCopy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.karga.android.debug.KargaChatRoutePreview

/**
 * BL-24: the drawer and the search do what a tap asks, through the real route: another chat opens while a reply runs,
 * the chat on screen is marked however it came there and is not read again, deleting it leaves a new chat, and the Tasks
 * row is not drawn (K83).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w412dp-h915dp-xxxhdpi")
class DrawerTapRouteTest {
    @get:Rule val compose = createAndroidComposeRule<FrameHostActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun reset() {
        scope.cancel()
    }

    /** The server's chats, as the drawer lists them: A is the one this phone's message starts. */
    private val chats = listOf(
        ChatSummary(id = "started", title = "Chat A", startedAt = 1.0),
        ChatSummary(id = "b", title = "Chat B", startedAt = 2.0),
        ChatSummary(id = "broken", title = "Chat C", startedAt = 3.0),
    )

    /**
     * A port over a server the test holds: each chat's rows as the server has them, an outbox by chat, a live stream,
     * and what the port was asked. A new chat's first message makes it "started".
     */
    private class Port : TypedChatPort {
        /** The port's own stored chat: one value for [storedChat] and [storedChatFlow]. */
        private val storedFlow = MutableStateFlow<String?>(null)
        var stored: String?
            get() = storedFlow.value
            set(value) {
                storedFlow.value = value
            }
        override fun storedChat(): String? = stored
        override val storedChatFlow: StateFlow<String?> get() = storedFlow

        class Message(val chat: String, val id: String, val text: String) {
            var reply = ""
            var ended = false
        }

        val calls = mutableListOf<String>()
        val reads = mutableListOf<String>()
        val sent = mutableListOf<String>()
        val outbox = LinkedHashMap<String, MutableList<WaitingMessage>>()

        /** The live pieces of the chat on screen, as the server streams them. */
        val live = MutableSharedFlow<TypedChatUpdate>(extraBufferCapacity = 8)

        /** What was sent into each chat, as Hermes 1.0 files it: a message's id, its text, its reply so far, whether its turn ended. */
        val messages = ArrayList<Message>()

        /** The server's rows of a chat nothing was sent into here: what an open or a launch's restore reads. */
        val rows = HashMap<String, List<TypedChatTurn>>()

        var list: List<ChatSummary> = emptyList()

        /** A send's reply that starts and never ends, while set; else one that ends at once. */
        var running = false

        /** Reads of the chat on screen the stage makes when a chat comes up. */
        var usageReads = 0
        var goalReads = 0

        private fun key() = stored ?: "new"

        override fun send(text: String): Flow<TypedChatUpdate> = send(text, emptyList(), "", emptyList())

        override fun send(text: String, pictures: List<SentPicture>, id: String, staged: List<StagedAttachment>): Flow<TypedChatUpdate> {
            sent += text
            // the first message of a new chat gives it its id, and what was kept for the new chat is its (the real port
            // rekeys the outbox as the server names the chat)
            if (stored == null) {
                stored = "started"
                outbox["started"] = outbox.remove("new") ?: mutableListOf()
            }
            messages += Message(stored!!, id, text).apply {
                reply = if (running) "wor" else ""
                ended = !running
            }
            return if (running) flow { emit(TypedChatUpdate.Reply("wor")); awaitCancellation() } else flowOf(TypedChatUpdate.Complete)
        }

        /** The chat's turns as the server holds them, and what its answer says by identity (BL-11): the admission that runs, and each row's message. */
        private fun held(chat: String): ChatOpen {
            val own = messages.filter { it.chat == chat }
            if (own.isEmpty()) return rows[chat]?.let { ChatOpen.Opened(it) } ?: ChatOpen.None
            val turns = own.map { TypedChatTurn(prompt = it.text, reply = it.reply, status = if (it.ended) TypedChatTurn.Status.Complete else TypedChatTurn.Status.Sending, turnId = if (it.ended) null else "t1", sentAs = it.id) }
            val pending = own.filter { !it.ended }.map { Gateway.PendingAdmission("adm-${it.id}", "started", it.id, it.text) }
            return ChatOpen.Opened(turns, Gateway.ResumeIds(pending, own.map { listOf(it.id) }))
        }

        override fun watch(): Flow<TypedChatUpdate> = live

        override suspend fun history(): ChatOpen {
            reads += "history"
            return stored?.let { held(it) } ?: ChatOpen.None
        }

        override suspend fun openChat(id: String): ChatOpen {
            calls += "open $id"
            reads += id
            if (id == "broken") return ChatOpen.Failed("not_found")
            // the real port makes a chat its own as its resume is answered
            stored = id
            return held(id)
        }

        override suspend fun chats(): ChatListRead = ChatListRead.Rows(list)

        override suspend fun keep(message: WaitingMessage) {
            outbox.getOrPut(key()) { mutableListOf() } += message
        }

        override suspend fun drop(id: String) {
            outbox.values.forEach { it.removeAll { it.id == id } }
        }

        /** What the outbox holds for the chat on screen; a message the server was sent is one that left the phone. */
        override suspend fun held(): List<HeldMessage> = outbox[key()].orEmpty().map { HeldMessage(it, sent = messages.any { m -> m.id == it.id }) }

        override fun leaveChat() {
            calls += "leaveChat"
            stored = null
        }

        override suspend fun forgetSession() {
            calls += "forgetSession"
        }

        /** How the server answers a delete. */
        var deleteAnswer: ChatDeleteResult = ChatDeleteResult.Deleted

        override suspend fun deleteChat(id: String, requestKey: String): ChatDeleteResult {
            calls += "delete $id"
            if (deleteAnswer == ChatDeleteResult.Deleted) {
                list = list.filterNot { it.id == id }
                outbox -= id
            }
            return deleteAnswer
        }

        override suspend fun contextUsage(): ContextUsage? {
            usageReads++
            return null
        }

        override suspend fun goalStatus(): String? {
            goalReads++
            return null
        }
    }

    private fun port(): Port = Port().apply {
        list = chats
        rows["started"] = listOf(TypedChatTurn(prompt = "earlier", reply = "answer", status = TypedChatTurn.Status.Complete))
        rows["b"] = listOf(TypedChatTurn(prompt = "other", reply = "answer", status = TypedChatTurn.Status.Complete))
    }

    private fun mic() = object : VoiceCapture {
        override val frames = kotlinx.coroutines.flow.emptyFlow<VoiceCapture.Frame>()
        override fun start() = Unit
        override fun stop() = Unit
    }

    private fun voice() = SttController(mic(), StubEngine(), scope, hasMicrophonePermission = { false })

    private fun show(port: Port, demo: DemoChat? = null): KargaLiveChat {
        val live = KargaLiveChat(scope, voice(), { SttSettings() }, port)
        compose.setContent {
            KargaChatRoutePreview(
                live, dictationOn = demo != null, serverHost = if (demo != null) KargaDemoCopy.STATUS else "studio",
                media = demo?.media, demo = demo, onQuitDemo = {}, bots = demo?.bots ?: KargaBotsPort.None,
            )
        }
        compose.waitForIdle()
        return live
    }

    private fun openDrawer() {
        compose.onNodeWithContentDescription("Menu").performClick()
        compose.onNodeWithText("New chat").assertIsDisplayed()
    }

    private fun closed(vararg texts: String) = compose.waitUntil(5_000) { texts.all { compose.onAllNodesWithText(it).fetchSemanticsNodes().isEmpty() } }

    @Test
    fun `another chat opens while a reply runs, and back the reply is there whole, its waiting message goes, and a chat that cannot be opened leaves the line`() {
        val port = port().apply { running = true }
        val live = show(port)
        compose.runOnIdle { live.chat.edit("hello"); live.chat.send() }
        compose.waitForIdle()
        assertEquals(TypedChatTurn.Status.Sending, live.chat.state.value.turns.last().status)
        compose.runOnIdle { live.chat.edit("second"); live.chat.send() }
        compose.waitForIdle()
        assertEquals(listOf("second"), live.chat.state.value.waiting.map { it.text })

        // the drawer: B opens over the running reply, and A's row is the one marked before and B's after
        openDrawer()
        compose.onNodeWithText("Chat A").assertIsSelected()
        compose.onNodeWithText("Chat B").performClick()
        closed("New chat")
        assertEquals(listOf("open b"), port.calls)
        assertEquals(listOf("other"), live.chat.state.value.turns.map { it.prompt })

        // back to A: its reply is on screen as the server holds it, once, and goes on there
        openDrawer()
        compose.onNodeWithText("Chat B").assertIsSelected()
        compose.onNodeWithText("Chat A").performClick()
        closed("New chat")
        assertEquals(listOf("open b", "open started"), port.calls)
        compose.runOnIdle {
            assertEquals(listOf("hello" to "wor"), live.chat.state.value.turns.map { it.prompt to it.reply })
            assertEquals(TypedChatTurn.Status.Sending, live.chat.state.value.turns.last().status)
            assertEquals("the message that waited in A is back", listOf("second"), live.chat.state.value.waiting.map { it.text })
        }
        port.running = false
        port.messages.first().reply = "working"
        port.live.tryEmit(TypedChatUpdate.Delta("king"))
        port.live.tryEmit(TypedChatUpdate.Complete)
        compose.waitForIdle()
        port.messages.first().ended = true
        compose.runOnIdle {
            assertEquals("the reply, whole, once", listOf("hello" to "working", "second" to ""), live.chat.state.value.turns.map { it.prompt to it.reply })
            assertEquals(TypedChatTurn.Status.Complete, live.chat.state.value.turns.last().status)
            assertEquals("and the message that waited went, once", listOf("hello", "second"), port.sent)
        }

        // a chat that cannot be opened, over a running reply: a new chat with the line and its Retry
        port.running = true
        compose.runOnIdle { live.chat.edit("third"); live.chat.send() }
        compose.waitForIdle()
        openDrawer()
        compose.onNodeWithText("Chat A").assertIsSelected()
        compose.onNodeWithText("Chat C").performClick()
        closed("New chat")
        compose.waitUntil(5_000) { compose.onAllNodesWithText(KargaChatCopy.CHAT_NOT_OPENED).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle {
            assertEquals("a new chat is on screen, never the chat that ran half followed", emptyList<TypedChatTurn>(), live.chat.state.value.turns)
        }
        assertEquals(listOf("open b", "open started", "open broken", "leaveChat", "forgetSession"), port.calls)
        compose.onNodeWithText(KargaChatCopy.RETRY).performClick()
        compose.waitForIdle()
        assertEquals(listOf("open b", "open started", "open broken", "leaveChat", "forgetSession", "open broken"), port.calls)
    }

    @Test
    fun `a tap on the chat on screen reads nothing again, idle or mid-turn, and the drawer closes`() {
        val port = port().apply { stored = "started" }
        val live = show(port)
        compose.waitForIdle()
        openDrawer()
        compose.onNodeWithText("Chat A").performClick()
        closed("New chat")
        assertEquals("idle: nothing is read again", listOf("history"), port.reads)

        port.running = true
        compose.runOnIdle { live.chat.edit("count"); live.chat.send() }
        compose.waitForIdle()
        openDrawer()
        compose.onNodeWithText("Chat A").performClick()
        closed("New chat")
        assertEquals("mid-turn: nothing is read again", listOf("history"), port.reads)
        compose.runOnIdle {
            assertEquals(listOf("earlier", "count"), live.chat.state.value.turns.map { it.prompt })
            assertEquals(TypedChatTurn.Status.Sending, live.chat.state.value.turns.last().status)
            assertEquals("and the reply goes on", "wor", live.chat.state.value.turns.last().reply)
        }
    }

    @Test
    fun `a tap on the chat on screen in the search reads nothing again, and the search closes`() {
        val port = port().apply { stored = "started" }
        val live = show(port)
        compose.waitForIdle()
        openDrawer()
        compose.onNodeWithText("Search chats").performClick()
        compose.onNodeWithText("Chat A").assertIsSelected().performClick()
        closed("3 chats")
        compose.waitForIdle()
        assertEquals(listOf("history"), port.reads)
        openDrawer()
        compose.onNodeWithText("Search chats").performClick()
        compose.onNodeWithText("Chat B").performClick()
        closed("3 chats")
        compose.waitForIdle()
        assertEquals(listOf("history", "b"), port.reads)
    }

    @Test
    fun `the drawer marks the chat on screen however it came there`() {
        val port = port().apply { stored = "started" }
        val live = show(port)
        compose.waitForIdle()
        // after a launch restored a chat
        openDrawer()
        compose.onNodeWithText("Chat A").assertIsSelected()
        compose.onNodeWithText("Chat B").assertIsNotSelected()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        closed("New chat")

        // after New chat: none; then after the first message of a new chat: marked, and the stage reads nothing again for it
        compose.runOnIdle { live.chat.newChat() }
        compose.waitForIdle()
        openDrawer()
        compose.onNodeWithText("Chat A").assertIsNotSelected()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        closed("New chat")
        val usage = port.usageReads
        val goal = port.goalReads
        port.running = true
        compose.runOnIdle { live.chat.edit("hello"); live.chat.send() }
        compose.waitForIdle()
        openDrawer()
        compose.onNodeWithText("Chat A").assertIsSelected()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        closed("New chat")
        assertEquals("the stage's reads are not made again for the id the message gave the chat", usage, port.usageReads)
        assertEquals(goal, port.goalReads)

        // after a chat that could not be opened: the one before again
        compose.runOnIdle { live.chat.stop() }
        compose.waitForIdle()
        openDrawer()
        compose.onNodeWithText("Chat C").performClick()
        closed("New chat")
        compose.waitUntil(5_000) { compose.onAllNodesWithText(KargaChatCopy.CHAT_NOT_OPENED).fetchSemanticsNodes().isNotEmpty() }
        openDrawer()
        compose.onNodeWithText("Chat A").assertIsSelected()
        compose.onNodeWithText("Chat C").assertIsNotSelected()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        closed("New chat")

        // after New chat: none
        compose.runOnIdle { live.chat.newChat() }
        compose.waitForIdle()
        openDrawer()
        compose.onNodeWithText("Chat A").assertIsNotSelected()
        compose.onNodeWithText("Chat B").assertIsNotSelected()
    }

    @Test
    fun `deleting the chat on screen leaves a new chat, and the drawer's list no longer has it`() {
        val port = port().apply { stored = "started" }
        val live = show(port)
        compose.waitForIdle()
        compose.runOnIdle { live.chat.edit("typed in it") }
        openDrawer()
        compose.onNodeWithText("Chat A").performTouchInput { longClick() }
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete this chat?").assertIsDisplayed()
        compose.onNodeWithText("Delete").performClick()
        closed("Delete this chat?")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("earlier").fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle {
            assertEquals(listOf("delete started", "leaveChat", "forgetSession"), port.calls)
            assertEquals(emptyList<TypedChatTurn>(), live.chat.state.value.turns)
            assertEquals("", live.chat.state.value.draft)
        }
        compose.onNodeWithText("Chat A").assertDoesNotExist()
        compose.onNodeWithText("Chat B").assertIsDisplayed()
    }

    @Test
    fun `a chat Hermes is still in stays on screen and in the list`() {
        val port = port().apply {
            stored = "started"
            deleteAnswer = ChatDeleteResult.Busy
        }
        val live = show(port)
        compose.waitForIdle()
        compose.runOnIdle { live.chat.edit("typed in it") }
        openDrawer()
        compose.onNodeWithText("Chat A").performTouchInput { longClick() }
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete this chat?").assertIsDisplayed()
        compose.onNodeWithText("Delete").performClick()
        closed("Delete this chat?")
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(listOf("delete started"), port.calls)
            assertEquals("the chat is still on screen", listOf("earlier"), live.chat.state.value.turns.map { it.prompt })
            assertEquals("typed in it", live.chat.state.value.draft)
            assertEquals("started", port.stored)
        }
        compose.onNodeWithText("Chat A").assertIsDisplayed()
        compose.onNodeWithText("Chat B").assertIsDisplayed()
    }

    @Test
    fun `the Tasks row is not drawn in the app`() {
        show(port())
        compose.waitForIdle()
        openDrawer()
        compose.onNodeWithText("Tasks").assertDoesNotExist()
        compose.onNodeWithText("Automations").assertIsDisplayed()
        compose.onNodeWithText("Capabilities").assertIsDisplayed()
    }

    @Test
    fun `the Tasks row is not drawn in the demo`() {
        val temp = org.junit.rules.TemporaryFolder()
        temp.create()
        try {
            val demo = DemoChat(scope, voice(), temp.root)
            val live = show(Port(), demo)
            compose.waitForIdle()
            openDrawer()
            compose.onNodeWithText("Tasks").assertDoesNotExist()
            compose.onNodeWithText(KargaDemoCopy.QUIT).assertIsDisplayed()
            compose.onNodeWithText("New chat").assertIsDisplayed()
        } finally {
            temp.delete()
        }
    }
}
