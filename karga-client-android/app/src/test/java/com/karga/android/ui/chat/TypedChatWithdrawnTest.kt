package com.karga.android.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A request Hermes withdraws leaves the turn (V, 2026-11-26: a clarify timed out at 22:23:59, its card stayed up, and
 * answering it at 22:24:22 crashed the app).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatWithdrawnTest {

    @Test
    fun `a withdrawn question leaves the turn and cannot be answered, and the reply goes on`() = runTest {
        var answered = 0
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                emit(TypedChatUpdate.QuestionAsked(TurnQuestion("srq-1", "Paste the file's link.", emptyList())))
                emit(TypedChatUpdate.Withdrawn("srq-1"))
                emit(TypedChatUpdate.Delta("No link, so I used the shared file."))
                awaitCancellation()
            }

            override fun answerQuestion(requestId: String, answer: String): Boolean {
                answered++
                return true
            }
        }, backgroundScope)
        controller.edit("Put the designs in Figma")
        controller.send()
        runCurrent()
        val turn = controller.state.value.turns.last()
        assertNull("the card is gone", turn.question)
        assertTrue("the reply is still running", controller.state.value.busy)
        assertEquals("No link, so I used the shared file.", turn.reply)
        controller.answerQuestion("https://www.figma.com/design/abc")
        assertEquals("nothing to answer any more", 0, answered)
    }

    @Test
    fun `an answered question is kept when a late withdrawal arrives`() {
        val answered = TypedChatState(
            turns = listOf(TypedChatTurn("q", question = TurnQuestion("srq-2", "Which?", listOf("A"), answer = "A"))),
        )
        assertEquals("A", answered.apply(TypedChatUpdate.Withdrawn("srq-2")).turns.last().question?.answer)
    }

    @Test
    fun `a stopped turn takes its unanswered question with it`() = runTest {
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                emit(TypedChatUpdate.QuestionAsked(TurnQuestion("srq-3", "Paste the file's link.", emptyList())))
                awaitCancellation()
            }
        }, backgroundScope)
        controller.edit("Put the designs in Figma")
        controller.send()
        runCurrent()
        assertTrue(controller.state.value.turns.last().question != null)
        controller.stop()
        runCurrent()
        assertNull("nothing is left to answer on a stopped turn", controller.state.value.turns.last().question)
    }
}
