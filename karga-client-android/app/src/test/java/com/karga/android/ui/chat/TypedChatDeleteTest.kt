package com.karga.android.ui.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deleting a stored chat (F17.05, BL-24): on Deleted, the chat on screen is left as New chat leaves one, with what waited
 * in it; a chat opened meanwhile stays; busy, refused and unconfirmed change nothing here, and only an unconfirmed delete
 * keeps its key for the same tap again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatDeleteTest {

    /** A port with a record of its own chat and an outbox by chat, as the real port keeps them, and what it was told. */
    private class Port : TypedChatPort {
        /** The port's own chat, as the real port's [GatewayChatPort.openStoredChat]: one value for both of the port's ways of saying it. */
        val storedFlow = MutableStateFlow<String?>(null)
        var stored: String?
            get() = storedFlow.value
            set(value) {
                storedFlow.value = value
            }
        override fun storedChat(): String? = stored
        override val storedChatFlow: StateFlow<String?> get() = storedFlow
        val calls = mutableListOf<String>()

        /** What each chat's outbox holds, by the chat's key. */
        val outbox = LinkedHashMap<String, MutableList<WaitingMessage>>()
        val sent = mutableListOf<String>()

        /** A send's reply that starts and never ends, while set; else one that ends at once. */
        var running = false

        /** How the server answers; [answer] makes it wait for the test. */
        var saysYes: ChatDeleteResult = ChatDeleteResult.Deleted
        var answer: CompletableDeferred<ChatDeleteResult>? = null

        /** The key each delete went under, in order. */
        val keys = mutableListOf<String>()

        private fun key() = stored ?: "new"

        override fun send(text: String): Flow<TypedChatUpdate> {
            sent += text
            // the first message of a new chat gives it its id, and what was kept for the new chat is its (the real port
            // rekeys the outbox as the server names the chat)
            if (stored == null) {
                stored = "started"
                outbox["started"] = outbox.remove("new") ?: mutableListOf()
            }
            return if (running) flow { emit(TypedChatUpdate.Delta("working")); awaitCancellation() } else flowOf(TypedChatUpdate.Complete)
        }

        override suspend fun keep(message: WaitingMessage) {
            outbox.getOrPut(key()) { mutableListOf() } += message
        }

        override suspend fun drop(id: String) {
            outbox.values.forEach { it.removeAll { it.id == id } }
        }

        override suspend fun held(): List<HeldMessage> = outbox[key()].orEmpty().map { HeldMessage(it, sent = false) }

        override suspend fun history(): ChatOpen = rows(stored ?: return ChatOpen.None)

        override suspend fun openChat(id: String): ChatOpen {
            // the real port makes a chat its own as its resume is answered
            stored = id
            return rows(id)
        }

        private fun rows(id: String) = ChatOpen.Opened(listOf(TypedChatTurn(prompt = "in $id", reply = "reply of $id", status = TypedChatTurn.Status.Complete)))

        override fun leaveChat() {
            calls += "leaveChat"
            stored = null
        }

        override suspend fun forgetSession() {
            calls += "forgetSession"
        }

        override suspend fun deleteChat(id: String, requestKey: String): ChatDeleteResult {
            calls += "delete $id"
            keys += requestKey
            val result = answer?.await() ?: saysYes
            // as the real port: a deleted chat takes its outbox entries with it
            if (result == ChatDeleteResult.Deleted) outbox -= id
            return result
        }
    }

    private val gone = listOf("leaveChat", "forgetSession")

    @Test
    fun `deleting the chat a launch restored leaves a new chat, and nothing of it waits or arrives`() = runTest {
        val port = Port().apply { stored = "restored" }
        val controller = TypedChatController(port, backgroundScope)
        controller.loadHistory()
        runCurrent()
        assertEquals(listOf("in restored"), controller.state.value.turns.map { it.prompt })
        controller.edit("typed in it")
        assertEquals("restored", controller.chatOnScreen.value)

        assertEquals(ChatDeleteResult.Deleted, controller.deleteChat("restored"))
        runCurrent()
        assertEquals("a new chat, with nothing of the old one", emptyList<TypedChatTurn>(), controller.state.value.turns)
        assertEquals("", controller.state.value.draft)
        assertEquals(emptyList<WaitingMessage>(), controller.state.value.waiting)
        assertNull(controller.state.value.openId)
        assertFalse(controller.state.value.loadingChat)
        assertEquals("and none is the one on screen", null, controller.chatOnScreen.value)
        assertNull("the port forgot it", port.stored)
        assertEquals(listOf("delete restored") + gone, port.calls)
        assertEquals("nothing was sent", emptyList<String>(), port.sent)
    }

    @Test
    fun `deleting the chat this phone's message started leaves a new chat`() = runTest {
        val port = Port()
        val controller = TypedChatController(port, backgroundScope)
        controller.loadHistory()
        runCurrent()
        controller.edit("hello")
        controller.send()
        runCurrent()
        assertEquals("started", controller.chatOnScreen.value)
        assertEquals(listOf("hello"), controller.state.value.turns.map { it.prompt })

        assertEquals(ChatDeleteResult.Deleted, controller.deleteChat("started"))
        runCurrent()
        assertEquals(emptyList<TypedChatTurn>(), controller.state.value.turns)
        assertNull(controller.state.value.openId)
        assertEquals(null, controller.chatOnScreen.value)
        assertNull(port.stored)
        assertEquals(listOf("delete started") + gone, port.calls)
    }

    @Test
    fun `deleting the chat on screen, its reply running and a message waiting behind it, takes the waiting message with it`() = runTest {
        val port = Port().apply { running = true }
        val controller = TypedChatController(port, backgroundScope)
        controller.edit("first")
        controller.send()
        runCurrent()
        controller.edit("second")
        controller.send()
        runCurrent()
        assertEquals(TypedChatTurn.Status.Sending, controller.state.value.turns.last().status)
        val waiting = controller.state.value.waiting.single()
        assertEquals("second", waiting.text)
        assertTrue("kept in the outbox under its chat", port.outbox.getValue("started").any { it.id == waiting.id })

        assertEquals(ChatDeleteResult.Deleted, controller.deleteChat("started"))
        runCurrent()
        val state = controller.state.value
        assertEquals("a new chat: no turn, nothing waiting, nothing in the composer", TypedChatState(), state)
        assertEquals("the reply's follower here ended", emptyList<TypedChatTurn>(), state.turns)
        assertEquals("its entry went with the chat", emptyMap<String, List<WaitingMessage>>(), port.outbox.toMap())
        assertEquals("nothing went for it", listOf("first"), port.sent)
        assertEquals(listOf("delete started") + gone, port.calls)
        // and what the outbox would have brought back brings nothing back
        runCurrent()
        assertEquals(TypedChatState(), controller.state.value)
    }

    @Test
    fun `deleting another chat leaves the one on screen and the port where it is`() = runTest {
        val port = Port()
        val controller = TypedChatController(port, backgroundScope)
        controller.openChat("on-screen")
        runCurrent()
        controller.edit("typed here")
        assertEquals(ChatDeleteResult.Deleted, controller.deleteChat("another"))
        runCurrent()
        assertEquals(listOf("in on-screen"), controller.state.value.turns.map { it.prompt })
        assertEquals("on-screen", controller.state.value.openId)
        assertEquals("typed here", controller.state.value.draft)
        assertEquals("on-screen", port.stored)
        assertEquals("nothing is left or forgotten", listOf("delete another"), port.calls)
    }

    @Test
    fun `a chat opened by the person while the delete was on its way stays`() = runTest {
        val port = Port().apply { answer = CompletableDeferred() }
        val controller = TypedChatController(port, backgroundScope)
        controller.openChat("doomed")
        runCurrent()
        val deleting = async { controller.deleteChat("doomed") }
        runCurrent()
        assertEquals(listOf("delete doomed"), port.calls)

        controller.openChat("elsewhere")
        runCurrent()
        assertEquals("elsewhere", controller.state.value.openId)
        port.answer!!.complete(ChatDeleteResult.Deleted)
        assertEquals(ChatDeleteResult.Deleted, deleting.await())
        runCurrent()
        assertEquals("the chat opened meanwhile stays", listOf("in elsewhere"), controller.state.value.turns.map { it.prompt })
        assertEquals("elsewhere", controller.state.value.openId)
        assertEquals("elsewhere", port.stored)
        assertEquals("nothing is left or forgotten", listOf("delete doomed"), port.calls)
    }

    @Test
    fun `the screen is left only on Deleted`() = runTest {
        for (outcome in listOf(ChatDeleteResult.Busy, ChatDeleteResult.Rejected, ChatDeleteResult.Unconfirmed)) {
            val port = Port().apply { stored = "restored"; saysYes = outcome }
            val controller = TypedChatController(port, backgroundScope)
            controller.loadHistory()
            runCurrent()
            controller.edit("typed in it")
            assertEquals(outcome, controller.deleteChat("restored"))
            runCurrent()
            assertEquals("$outcome: the chat is still on screen", listOf("in restored"), controller.state.value.turns.map { it.prompt })
            assertEquals("typed in it", controller.state.value.draft)
            assertEquals("restored", controller.chatOnScreen.value)
            assertEquals("restored", port.stored)
            assertEquals("$outcome: nothing is left or forgotten", listOf("delete restored"), port.calls)
        }
    }

    @Test
    fun `the same key again while the answer is not confirmed, and a new one once it is`() = runTest {
        val port = Port().apply { saysYes = ChatDeleteResult.Unconfirmed }
        val controller = TypedChatController(port, backgroundScope)
        assertEquals(ChatDeleteResult.Unconfirmed, controller.deleteChat("restored"))
        assertEquals(ChatDeleteResult.Unconfirmed, controller.deleteChat("restored"))
        port.saysYes = ChatDeleteResult.Busy
        assertEquals(ChatDeleteResult.Busy, controller.deleteChat("restored"))
        port.saysYes = ChatDeleteResult.Deleted
        assertEquals(ChatDeleteResult.Deleted, controller.deleteChat("restored"))
        assertEquals("the key stays until the delete is answered, then a new one", listOf(port.keys[0], port.keys[0], port.keys[0], port.keys[3]), port.keys)
        assertNotEquals(port.keys[0], port.keys[3])
        assertTrue("a key is a key", port.keys.all { it.isNotBlank() })
        // a refused try does not keep its key either
        val other = Port().apply { saysYes = ChatDeleteResult.Rejected }
        val second = TypedChatController(other, backgroundScope)
        assertEquals(ChatDeleteResult.Rejected, second.deleteChat("restored"))
        assertEquals(ChatDeleteResult.Rejected, second.deleteChat("restored"))
        assertNotEquals(other.keys[0], other.keys[1])
    }
}
