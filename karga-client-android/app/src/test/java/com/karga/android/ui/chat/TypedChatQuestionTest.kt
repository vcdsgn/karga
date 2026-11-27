package com.karga.android.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Questions asked during a turn (F12.01): an answer changes the card only when the port delivered it. */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatQuestionTest {

    private val question = TurnQuestion(
        requestId = "srq-2",
        question = "Which database?",
        options = listOf("sqlite", "postgres"),
    )

    @Test
    fun `a question is shown on the turn and a delivered answer is recorded`() = runTest {
        val answers = mutableListOf<Pair<String, String>>()
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                emit(TypedChatUpdate.QuestionAsked(question))
                awaitCancellation()
            }

            override fun answerQuestion(requestId: String, answer: String): Boolean {
                answers.add(requestId to answer)
                return true
            }
        }, this)
        controller.edit("pick a store")
        controller.send()
        runCurrent()
        assertEquals(question, controller.state.value.turns.last().question)
        controller.answerQuestion("postgres")
        assertEquals(listOf("srq-2" to "postgres"), answers)
        assertEquals("postgres", controller.state.value.turns.last().question?.answer)
        controller.newChat()
    }

    @Test
    fun `a skipped question records an empty answer`() = runTest {
        val answers = mutableListOf<String>()
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                emit(TypedChatUpdate.QuestionAsked(question))
                awaitCancellation()
            }

            override fun answerQuestion(requestId: String, answer: String): Boolean {
                answers.add(answer)
                return true
            }
        }, this)
        controller.edit("pick a store")
        controller.send()
        runCurrent()
        controller.answerQuestion("")
        assertEquals(listOf(""), answers)
        assertEquals("", controller.state.value.turns.last().question?.answer)
        controller.newChat()
    }

    @Test
    fun `an answer that could not be delivered leaves the question open`() = runTest {
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                emit(TypedChatUpdate.QuestionAsked(question))
                awaitCancellation()
            }

            override fun answerQuestion(requestId: String, answer: String): Boolean = false
        }, this)
        controller.edit("pick a store")
        controller.send()
        runCurrent()
        controller.answerQuestion("sqlite")
        assertNull(controller.state.value.turns.last().question?.answer)
        controller.newChat()
    }
}
