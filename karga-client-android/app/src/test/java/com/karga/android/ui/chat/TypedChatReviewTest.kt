package com.karga.android.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Hermes sends its background review summary after the reply has completed. The summary stays on the turn it
 * followed, in arrival order, and a new message stops listening for the previous turn.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatReviewTest {

    private val summary = "\uD83D\uDCBE Self-improvement review: Skill 'butler' patched"

    @Test
    fun `a review summary after the reply is kept on the turn it followed`() = runTest {
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                emit(TypedChatUpdate.Delta("Done."))
                emit(TypedChatUpdate.Complete)
                emit(TypedChatUpdate.ReviewNotice(summary))
                awaitCancellation()
            }
        }, backgroundScope)
        controller.edit("save the note")
        controller.send()
        runCurrent()
        val turn = controller.state.value.turns.last()
        assertEquals(TypedChatTurn.Status.Complete, turn.status)
        assertEquals(listOf(summary), turn.notices)
    }

    @Test
    fun `review summaries keep their arrival order`() = runTest {
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                emit(TypedChatUpdate.Delta("Done."))
                emit(TypedChatUpdate.Complete)
                emit(TypedChatUpdate.ReviewNotice("first"))
                emit(TypedChatUpdate.ReviewNotice("second"))
                awaitCancellation()
            }
        }, backgroundScope)
        controller.edit("save the note")
        controller.send()
        runCurrent()
        assertEquals(listOf("first", "second"), controller.state.value.turns.last().notices)
    }

    @Test
    fun `a new message stops listening for the previous turn so its late summary is not shown on the new one`() = runTest {
        val firstTurn = Channel<TypedChatUpdate>(Channel.UNLIMITED)
        var calls = 0
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = if (++calls == 1) {
                firstTurn.receiveAsFlow()
            } else {
                flow {
                    emit(TypedChatUpdate.Delta("two"))
                    emit(TypedChatUpdate.Complete)
                    awaitCancellation()
                }
            }
        }, backgroundScope)
        controller.edit("one")
        controller.send()
        runCurrent()
        firstTurn.send(TypedChatUpdate.Delta("one"))
        firstTurn.send(TypedChatUpdate.Complete)
        runCurrent()
        controller.edit("two")
        controller.send()
        runCurrent()
        firstTurn.send(TypedChatUpdate.ReviewNotice(summary))
        runCurrent()
        val latest = controller.state.value.turns.last()
        assertEquals("two", latest.reply)
        assertEquals(emptyList<String>(), latest.notices)
    }
}
