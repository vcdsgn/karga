package com.karga.android.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Approvals asked during a turn (F11.01): an answer changes the card only when the port delivered it. */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatApprovalTest {

    private val approval = TurnApproval(
        requestId = "srq-1",
        command = "echo karga",
        reason = "check the server",
        allowSession = true,
        allowAlways = false,
    )

    @Test
    fun `an approval is shown on the turn and a delivered answer marks it answered`() = runTest {
        val answers = mutableListOf<Pair<String, TurnApprovalAnswer>>()
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                emit(TypedChatUpdate.ApprovalAsked(approval))
                awaitCancellation()
            }

            override fun answer(requestId: String, answer: TurnApprovalAnswer): Boolean {
                answers.add(requestId to answer)
                return true
            }
        }, this)
        controller.edit("run echo")
        controller.send()
        runCurrent()
        assertEquals(approval, controller.state.value.turns.last().approval)
        controller.answerApproval(TurnApprovalAnswer.Once)
        assertEquals(listOf("srq-1" to TurnApprovalAnswer.Once), answers)
        assertEquals(TurnApprovalAnswer.Once, controller.state.value.turns.last().approval?.answered)
        controller.newChat()
    }

    @Test
    fun `an approval asked after text follows that text`() = runTest {
        val says = "The cache takes 41 GB. I'll prune it."
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                emit(TypedChatUpdate.Delta(says))
                emit(TypedChatUpdate.ApprovalAsked(approval))
                awaitCancellation()
            }
        }, this)
        controller.edit("free up space")
        controller.send()
        runCurrent()
        val turn = controller.state.value.turns.last()
        // the screen draws the text up to each mark, then the cards: with no mark here, the card sat above its sentence
        assertEquals(listOf(TurnMark(at = says.length)), turn.timeline)
        assertEquals(approval, turn.approval)
        controller.newChat()
    }

    @Test
    fun `nothing is closed when Hermes asks before it has said anything`() = runTest {
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                emit(TypedChatUpdate.ApprovalAsked(approval))
                emit(TypedChatUpdate.ApprovalAsked(approval))
                awaitCancellation()
            }
        }, this)
        controller.edit("run echo")
        controller.send()
        runCurrent()
        assertEquals("no text, so no mark", emptyList<TurnMark>(), controller.state.value.turns.last().timeline)
        controller.newChat()
    }

    @Test
    fun `an answer that could not be delivered leaves the approval pending`() = runTest {
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                emit(TypedChatUpdate.ApprovalAsked(approval))
                awaitCancellation()
            }

            override fun answer(requestId: String, answer: TurnApprovalAnswer): Boolean = false
        }, this)
        controller.edit("run echo")
        controller.send()
        runCurrent()
        controller.answerApproval(TurnApprovalAnswer.Deny)
        assertNull(controller.state.value.turns.last().approval?.answered)
        controller.newChat()
    }
}
