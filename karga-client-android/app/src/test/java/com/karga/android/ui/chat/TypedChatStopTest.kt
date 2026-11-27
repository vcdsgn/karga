package com.karga.android.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stop (F06.04): the turn keeps its partial reply, ends as interrupted, and Hermes is asked to stop. */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatStopTest {

    @Test
    fun `stop keeps the partial reply, ends the turn as interrupted and asks Hermes to stop`() = runTest {
        var interrupted = 0
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                emit(TypedChatUpdate.Delta("The disk is"))
                awaitCancellation()
            }

            override suspend fun interrupt(): Boolean {
                interrupted++
                return true
            }
        }, this)
        controller.edit("count")
        controller.send()
        runCurrent()
        assertTrue(controller.state.value.busy)
        controller.stop()
        runCurrent()
        val turn = controller.state.value.turns.last()
        assertEquals("The disk is", turn.reply)
        assertEquals(TypedChatTurn.Status.Interrupted, turn.status)
        assertEquals(1, interrupted)
        assertTrue(!controller.state.value.busy)
        controller.newChat()
    }
}
