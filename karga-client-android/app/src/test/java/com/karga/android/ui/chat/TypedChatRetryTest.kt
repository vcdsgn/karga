package com.karga.android.ui.chat

import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Retry on an interrupted reply resends the latest prompt (F06.07, todo #118). */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatRetryTest {

    /** Each send streams a little, then the connection drops, so the turn ends as interrupted. */
    private fun droppingPort(sent: MutableList<String>) = object : TypedChatPort {
        override fun send(text: String): Flow<TypedChatUpdate> {
            sent.add(text)
            return flow {
                emit(TypedChatUpdate.Delta("partial"))
                throw IOException("connection lost")
            }
        }
    }

    @Test
    fun `retry sends the latest prompt again and keeps the interrupted turn above`() = runTest {
        val sent = mutableListOf<String>()
        val controller = TypedChatController(droppingPort(sent), this)
        controller.edit("count to ten")
        controller.send()
        runCurrent()
        assertEquals(TypedChatTurn.Status.Interrupted, controller.state.value.turns.last().status)
        controller.retry()
        runCurrent()
        assertEquals(listOf("count to ten", "count to ten"), sent)
        assertEquals(2, controller.state.value.turns.size)
        controller.newChat()
    }

    @Test
    fun `retry puts back what the user had typed in the composer`() = runTest {
        val sent = mutableListOf<String>()
        val controller = TypedChatController(droppingPort(sent), this)
        controller.edit("count to ten")
        controller.send()
        runCurrent()
        controller.edit("something else")
        controller.retry()
        runCurrent()
        assertEquals("something else", controller.state.value.draft)
        controller.newChat()
    }
}
