package com.karga.android.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Always answer from the approval's More sheet reaches the port with its choice (F11.03, todo #124). */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatAlwaysTest {

    @Test
    fun `an always answer reaches the port and marks the approval answered`() = runTest {
        val approval = TurnApproval(
            requestId = "srq-9",
            command = "make deploy",
            reason = "build the site",
            allowSession = true,
            allowAlways = true,
        )
        val answers = mutableListOf<TurnApprovalAnswer>()
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String) = flow {
                emit(TypedChatUpdate.ApprovalAsked(approval))
                awaitCancellation()
            }

            override fun answer(requestId: String, answer: TurnApprovalAnswer): Boolean {
                answers.add(answer)
                return true
            }
        }, this)
        controller.edit("make it")
        controller.send()
        runCurrent()
        controller.answerApproval(TurnApprovalAnswer.Always)
        assertEquals(listOf(TurnApprovalAnswer.Always), answers)
        assertEquals(TurnApprovalAnswer.Always, controller.state.value.turns.last().approval?.answered)
        controller.newChat()
    }
}
