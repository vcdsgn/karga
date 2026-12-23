package com.karga.android.ui.chat

import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatControllerTest {
    @Test
    fun `blank does not send, a message typed while busy waits for the turn, and each turn completes once`() = runTest {
        val sent = mutableListOf<String>()
        val controller = TypedChatController(TypedChatPort {
            sent.add(it)
            flowOf(TypedChatUpdate.Delta("The "), TypedChatUpdate.Delta("disk is full."), TypedChatUpdate.Complete)
        }, this)
        controller.edit("  ")
        controller.send()
        assertFalse(controller.state.value.busy)
        controller.edit("Check backup")
        controller.send()
        assertTrue(controller.state.value.busy)
        controller.edit("Next draft")
        controller.send()
        // karga-dev #24, #21: typed while the reply runs, it waits as the next message and leaves the composer
        assertEquals("Next draft", controller.state.value.waiting.single().text)
        assertEquals("", controller.state.value.draft)
        // and goes once that turn has ended
        runCurrent()
        assertEquals(listOf("Check backup", "Next draft"), sent)
        assertEquals(emptyList<WaitingMessage>(), controller.state.value.waiting)
        assertEquals(listOf("Check backup", "Next draft"), controller.state.value.turns.map { it.prompt })
        assertEquals(
            listOf(TypedChatTurn.Status.Complete, TypedChatTurn.Status.Complete),
            controller.state.value.turns.map { it.status },
        )
    }

    @Test
    fun `network failure preserves text and partial reply without resending`() = runTest {
        var attempts = 0
        val controller = TypedChatController(TypedChatPort {
            attempts++
            flow {
                emit(TypedChatUpdate.Delta("Partial"))
                throw IOException("fixture unavailable")
            }
        }, this)
        controller.edit("Check backup")
        controller.send()
        runCurrent()
        assertEquals(1, attempts)
        val turn = controller.state.value.turns.single()
        // the phone's own turn, so made here; only its submission and its id are the port's to say
        assertEquals(TypedChatTurn("Check backup", "Partial", TypedChatTurn.Status.Interrupted, wire = "Check backup", madeHere = true), turn.copy(submission = null, sentAs = null))
        // BL-11: the turn keeps its identity, with Hermes not known to have the message, so that Retry goes again under it
        assertTrue(turn.submission?.admitted == false)
    }

    @Test
    fun `end of stream without terminal update is interrupted`() = runTest {
        val controller = TypedChatController(TypedChatPort { flowOf(TypedChatUpdate.Delta("Partial")) }, this)
        controller.edit("Check backup")
        controller.send()
        runCurrent()
        assertEquals(TypedChatTurn.Status.Interrupted, controller.state.value.turns.single().status)
    }

    @Test
    fun `new chat cancels old request without affecting the replacement turn`() = runTest {
        var cancelled = false
        val controller = TypedChatController(TypedChatPort { text ->
            if (text == "Old") flow {
                try {
                    emit(TypedChatUpdate.Delta("Old partial"))
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            } else flowOf(TypedChatUpdate.Delta("New reply"), TypedChatUpdate.Complete)
        }, this)
        controller.edit("Old")
        controller.send()
        runCurrent()
        controller.newChat()
        controller.edit("New")
        controller.send()
        runCurrent()
        assertTrue(cancelled)
        assertEquals(TypedChatTurn("New", "New reply", TypedChatTurn.Status.Complete, wire = "New", madeHere = true), controller.state.value.turns.single().copy(sentAs = null))
    }

    /**
     * karga-dev #27: a new chat tells the port first that no chat is current, and only then is the screen cleared. The
     * last chat's record is cleared afterwards; a read for the new chat that fires meanwhile must not find it (the
     * phone showed the chat before's level over a new chat).
     */
    @Test
    fun `new chat tells the port that no chat is current before the screen shows it`() = runTest {
        val calls = mutableListOf<String>()
        lateinit var controller: TypedChatController
        val port = object : TypedChatPort {
            override fun send(text: String) = flowOf<TypedChatUpdate>()
            override suspend fun openChat(id: String) = ChatOpen.Opened(listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete)))
            override fun leaveChat() {
                calls += "leaveChat with ${controller.state.value.turns.size} turn on screen"
            }
            override suspend fun forgetSession() {
                calls += "forgetSession with ${controller.state.value.turns.size} turns on screen"
            }
        }
        controller = TypedChatController(port, this)
        assertTrue(controller.openChat("stored-9"))
        runCurrent()
        assertEquals(1, controller.state.value.turns.size)

        controller.newChat()
        assertEquals("told at once, while the chat before is still on screen", listOf("leaveChat with 1 turn on screen"), calls)
        assertEquals("and the screen shows the new chat", 0, controller.state.value.turns.size)
        runCurrent()
        assertEquals(
            listOf("leaveChat with 1 turn on screen", "forgetSession with 0 turns on screen"),
            calls,
        )
    }

    /**
     * karga-dev #27: the chat a launch restores is on screen with no chat id of its own, so a new chat over it must
     * still be another chat to the screen, which reads a chat's model and level again on each change.
     */
    @Test
    fun `the chat a launch restores counts as shown, and a new chat over it as another`() = runTest {
        val port = object : TypedChatPort {
            override fun send(text: String) = flowOf<TypedChatUpdate>()
            override suspend fun history() = ChatOpen.Opened(listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete)))
        }
        val controller = TypedChatController(port, this)
        val counts = mutableListOf<Int>()
        backgroundScope.launch { controller.chatsShown.collect { counts += it } }
        runCurrent()
        assertEquals(listOf(0), counts)

        controller.loadHistory()
        runCurrent()
        assertEquals("the restored chat is a chat shown", listOf(0, 1), counts)
        assertEquals(1, controller.state.value.turns.size)

        controller.newChat()
        runCurrent()
        assertEquals("and a new chat over it is another", listOf(0, 1, 2), counts)
        assertEquals(0, controller.state.value.turns.size)
    }

    /** karga-dev #27: a bot's new chat and a bot's chat that cannot open leave no chat current, as a new chat does. */
    @Test
    fun `a bot's new chat, and a bot's chat that cannot open, leave no chat current`() = runTest {
        val calls = mutableListOf<String>()
        val port = object : TypedChatPort {
            override fun send(text: String) = flowOf<TypedChatUpdate>()
            override suspend fun openChat(id: String): ChatOpen = ChatOpen.Failed(null)
            override fun leaveChat() {
                calls += "leaveChat"
            }
            override suspend fun forgetSession() {
                calls += "forgetSession"
            }
        }
        val controller = TypedChatController(port, this)
        controller.switchBot(null, "Draft")
        assertEquals("told at once, before the record is cleared", listOf("leaveChat"), calls)
        runCurrent()
        assertEquals(listOf("leaveChat", "forgetSession"), calls)

        calls.clear()
        controller.switchBot("karga-test", "Draft")
        runCurrent()
        assertEquals("a chat that cannot open leaves a new chat: no chat is current either", listOf("leaveChat", "forgetSession"), calls)
        assertEquals("Draft", controller.state.value.draft)
        assertEquals(0, controller.state.value.turns.size)
    }
}
