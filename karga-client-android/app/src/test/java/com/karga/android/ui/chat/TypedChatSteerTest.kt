package com.karga.android.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** A message sent during a reply steers it (F14); it leaves the draft only when the server queued it. */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatSteerTest {

    @Test
    fun `a message sent during a reply steers it and leaves the draft`() = runTest {
        val steered = mutableListOf<String>()
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                emit(TypedChatUpdate.Delta("Checking"))
                awaitCancellation()
            }

            override suspend fun steer(text: String): SteerResult {
                steered.add(text)
                return SteerResult.Queued
            }
        }, backgroundScope)
        controller.edit("check the disk")
        controller.send()
        runCurrent()
        controller.edit("also the logs")
        controller.send()
        runCurrent()
        assertEquals(listOf("also the logs"), steered)
        assertEquals("", controller.state.value.draft)
        assertEquals(listOf("also the logs"), controller.state.value.turns.last().steers)
    }

    @Test
    fun `a refused steer keeps what was typed`() = runTest {
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                emit(TypedChatUpdate.Delta("Checking"))
                awaitCancellation()
            }

            override suspend fun steer(text: String) = SteerResult.Failed
        }, backgroundScope)
        controller.edit("check the disk")
        controller.send()
        runCurrent()
        controller.edit("also the logs")
        controller.send()
        runCurrent()
        assertEquals("also the logs", controller.state.value.draft)
        assertEquals(emptyList<String>(), controller.state.value.turns.last().steers)
    }

    @Test
    fun `a send after the reply has finished starts a normal turn`() = runTest {
        var sent = 0
        var steered = 0
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                sent++
                emit(TypedChatUpdate.Delta("Done."))
                emit(TypedChatUpdate.Complete)
                awaitCancellation()
            }

            override suspend fun steer(text: String): SteerResult {
                steered++
                return SteerResult.Queued
            }
        }, backgroundScope)
        controller.edit("check the disk")
        controller.send()
        runCurrent()
        controller.edit("next question")
        controller.send()
        runCurrent()
        assertEquals(2, sent)
        assertEquals(0, steered)
    }
}
