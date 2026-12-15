package com.karga.android.ui.chat

import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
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
        assertEquals(TypedChatTurn("Check backup", "Partial", TypedChatTurn.Status.Interrupted), controller.state.value.turns.single())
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
        assertEquals(TypedChatTurn("New", "New reply", TypedChatTurn.Status.Complete), controller.state.value.turns.single())
    }
}
