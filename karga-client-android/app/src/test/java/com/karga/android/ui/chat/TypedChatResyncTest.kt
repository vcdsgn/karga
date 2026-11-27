package com.karga.android.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * After a reconnect the server's word on the open chat settles a reply the live stream never heard end
 * (V, 2026-11-26: the phone slept through the end of a long reply and the chat stayed on its spinners).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatResyncTest {

    private val resyncs = MutableSharedFlow<ChatResync>(extraBufferCapacity = 4)

    /** A reply that started one tool and then heard nothing more: the socket went away. */
    private val port = object : TypedChatPort {
        override fun send(text: String): Flow<TypedChatUpdate> = flow {
            emit(TypedChatUpdate.Delta("Looking at the designs."))
            emit(TypedChatUpdate.ToolStarted(ToolCall(ToolCall.Kind.File, "Vision analyze", "cover.png", running = true, id = "t1")))
            awaitCancellation()
        }

        override val resyncs: Flow<ChatResync> = this@TypedChatResyncTest.resyncs
    }

    private fun TestScope.sending(prompt: String): TypedChatController {
        val controller = TypedChatController(port, backgroundScope)
        controller.edit(prompt)
        controller.send()
        runCurrent()
        assertTrue(controller.state.value.busy)
        return controller
    }

    private fun done(prompt: String, reply: String) = TypedChatTurn(prompt, reply, TypedChatTurn.Status.Complete)

    @Test
    fun `a reply the server finished while the phone was away ends with the server's text and no spinner`() = runTest {
        val controller = sending("Build the landing page")
        val asked = System.nanoTime()
        resyncs.emit(ChatResync(listOf(done("Hi", "Hello"), done("Build the landing page", "The draft is ready.")), running = false, askedAt = asked))
        runCurrent()
        val state = controller.state.value
        assertFalse(state.busy)
        assertEquals("The draft is ready.", state.turns.last().reply)
        assertTrue(state.turns.last().tools.none { it.running })
        assertEquals(2, state.turns.size)
    }

    @Test
    fun `a reply still running on the server is left to its stream`() = runTest {
        val controller = sending("Build the landing page")
        resyncs.emit(ChatResync(listOf(done("Build the landing page", "")), running = true, askedAt = System.nanoTime()))
        runCurrent()
        assertTrue(controller.state.value.busy)
        assertEquals("Looking at the designs.", controller.state.value.turns.last().reply)
    }

    @Test
    fun `a prompt the server never received ends as interrupted and keeps its text for Retry`() = runTest {
        val controller = sending("Build the landing page")
        resyncs.emit(ChatResync(listOf(done("Hi", "Hello")), running = false, askedAt = System.nanoTime()))
        runCurrent()
        val last = controller.state.value.turns.last()
        assertFalse(controller.state.value.busy)
        assertEquals("Build the landing page", last.prompt)
        assertEquals(TypedChatTurn.Status.Interrupted, last.status)
        assertTrue(last.tools.none { it.running })
    }

    @Test
    fun `an answer asked for before the turn began does not end it`() = runTest {
        val asked = System.nanoTime()
        val controller = sending("Build the landing page")
        resyncs.emit(ChatResync(listOf(done("Hi", "Hello")), running = false, askedAt = asked))
        runCurrent()
        assertTrue(controller.state.value.busy)
    }

    @Test
    fun `a backend restart ends a spinning reply as interrupted`() = runTest {
        val controller = sending("Build the landing page")
        resyncs.emit(ChatResync(turns = null, running = false, askedAt = System.nanoTime()))
        runCurrent()
        assertFalse(controller.state.value.busy)
        assertEquals(TypedChatTurn.Status.Interrupted, controller.state.value.turns.last().status)
    }

    @Test
    fun `an idle chat shows turns it missed and leaves an up-to-date one alone`() = runTest {
        val controller = TypedChatController(port, backgroundScope)
        runCurrent() // the controller is listening before any reconnect, as in the app
        val server =listOf(done("Hi", "Hello"), done("Build the landing page", "The draft is ready."))
        resyncs.emit(ChatResync(server, running = false, askedAt = System.nanoTime()))
        runCurrent()
        assertEquals(server, controller.state.value.turns)
        resyncs.emit(ChatResync(server.take(1), running = false, askedAt = System.nanoTime()))
        runCurrent()
        assertEquals(server, controller.state.value.turns)
    }
}
