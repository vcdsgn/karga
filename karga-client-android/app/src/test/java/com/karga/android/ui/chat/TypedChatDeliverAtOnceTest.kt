package com.karga.android.ui.chat

import com.karga.android.ui.karga.chat.KargaChatCopy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * karga-dev #24: a message typed while the bot waits on a question or a value is that card's answer and reaches the
 * bot at once (a steer waits for the card, and Hermes joins the steers typed meanwhile into one row). While an
 * approval waits, a typed message waits as the next message instead.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatDeliverAtOnceTest {

    private val question = TurnQuestion(
        requestId = "srq-9",
        question = "Which one?",
        options = listOf("One", "Two"),
        position = 1,
        total = 1,
    )
    private val secret = TurnSecret("srq-7", TurnSecretKind.Sudo, "apt upgrade")
    private val approval = TurnApproval(
        requestId = "srq-1",
        command = "echo karga",
        reason = "check the server",
        allowSession = true,
        allowAlways = false,
    )

    /** A port whose every turn raises [raise] and then runs. It notes each answer and each steer it is asked for. */
    private class Port(private val raise: TypedChatUpdate, private val deliversAnswers: Boolean = true) : TypedChatPort {
        val answers = mutableListOf<Pair<String, String>>()
        val steers = mutableListOf<String>()

        override fun send(text: String) = flow {
            emit(raise)
            awaitCancellation()
        }

        override fun answerQuestion(requestId: String, answer: String): Boolean {
            answers += requestId to answer
            return deliversAnswers
        }

        override fun answerSecret(requestId: String, value: String): Boolean {
            answers += requestId to value
            return deliversAnswers
        }

        override fun answer(requestId: String, answer: TurnApprovalAnswer): Boolean = deliversAnswers

        override suspend fun steer(text: String): SteerResult {
            steers += text
            return SteerResult.Queued
        }
    }

    /** Opens a turn that ends on the card; the draft is then empty. */
    private fun TestScope.waitingOn(port: Port): TypedChatController =
        TypedChatController(port, backgroundScope).also { controller ->
            controller.edit("pick one for me")
            controller.send()
            runCurrent()
            assertEquals("", controller.state.value.draft)
        }

    @Test
    fun `a message typed while the bot waits on a question is its answer and reaches the bot at once`() = runTest {
        val port = Port(TypedChatUpdate.QuestionAsked(question))
        val controller = waitingOn(port)

        controller.edit("One, please")
        controller.send()
        runCurrent()

        assertEquals(listOf("srq-9" to "One, please"), port.answers)
        assertEquals(emptyList<String>(), port.steers)
        val turn = controller.state.value.turns.last()
        assertEquals("One, please", turn.question?.answer)
        assertEquals(emptyList<String>(), turn.steers)
        assertEquals("", controller.state.value.draft)
        assertFalse("the bot has its answer: it can take a message again", turn.waitingOnPerson)
    }

    @Test
    fun `a message typed while the bot asks for a value is that value and reaches the bot at once`() = runTest {
        val port = Port(TypedChatUpdate.SecretAsked(secret))
        val controller = waitingOn(port)

        controller.edit("hunter2")
        controller.send()
        runCurrent()

        assertEquals(listOf("srq-7" to "hunter2"), port.answers)
        assertEquals(emptyList<String>(), port.steers)
        assertNull(controller.state.value.turns.last().secret)
        assertEquals("", controller.state.value.draft)
        assertFalse(controller.state.value.turns.last().waitingOnPerson)
    }

    @Test
    fun `a message typed once the question is answered waits as the next message`() = runTest {
        val port = Port(TypedChatUpdate.QuestionAsked(question))
        val controller = waitingOn(port)
        controller.edit("One")
        controller.send()
        runCurrent()

        controller.edit("and make it quick")
        controller.send()
        runCurrent()

        assertEquals(listOf("srq-9" to "One"), port.answers)
        assertEquals(emptyList<String>(), port.steers)
        assertEquals("the bot is working on its answer: the next message waits for that turn to end", listOf("and make it quick"), controller.state.value.waiting.map { it.text })
    }

    @Test
    fun `a message typed while an approval waits waits as the next message`() = runTest {
        val port = Port(TypedChatUpdate.ApprovalAsked(approval))
        val controller = waitingOn(port)

        controller.edit("hold on")
        controller.send()
        runCurrent()

        assertEquals(emptyList<Pair<String, String>>(), port.answers)
        assertEquals(emptyList<String>(), port.steers)
        assertEquals(listOf("hold on"), controller.state.value.waiting.map { it.text })
        assertTrue("an approval takes no typed answer", controller.state.value.turns.last().waitingOnPerson)

        controller.answerApproval(TurnApprovalAnswer.Once)

        assertFalse("answered", controller.state.value.turns.last().waitingOnPerson)
        assertEquals("the reply still runs: the message goes when it ends", listOf("hold on"), controller.state.value.waiting.map { it.text })
    }

    @Test
    fun `an answer the phone could not deliver waits as the next message instead`() = runTest {
        val port = Port(TypedChatUpdate.QuestionAsked(question), deliversAnswers = false)
        val controller = waitingOn(port)

        controller.edit("One")
        controller.send()
        runCurrent()

        assertEquals(listOf("srq-9" to "One"), port.answers)
        assertEquals(emptyList<String>(), port.steers)
        assertEquals(listOf("One"), controller.state.value.waiting.map { it.text })
        assertNull("the card is still waiting", controller.state.value.turns.last().question?.answer)
        assertTrue(controller.state.value.turns.last().waitingOnPerson)
    }

    @Test
    fun `the line under a waiting message is_the_one_the_issue_asks_for`() {
        assertEquals("Sends when the bot can take it", KargaChatCopy.STEER_WAITING)
    }
}
