package com.karga.android.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A secret or password Hermes asks for (F13): delivered answers close the sheet, undelivered ones keep it (todo #125). */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatSecretTest {

    private val password = TurnSecret("srq-7", TurnSecretKind.Sudo, "apt upgrade")

    private fun askingPort(answers: MutableList<Pair<String, String>>, delivered: Boolean = true) = object : TypedChatPort {
        override fun send(text: String) = flow {
            emit(TypedChatUpdate.SecretAsked(password))
            awaitCancellation()
        }

        override fun answerSecret(requestId: String, value: String): Boolean {
            answers.add(requestId to value)
            return delivered
        }
    }

    @Test
    fun `a delivered password answer reaches the port and closes the sheet`() = runTest {
        val answers = mutableListOf<Pair<String, String>>()
        val controller = TypedChatController(askingPort(answers), this)
        controller.edit("upgrade")
        controller.send()
        runCurrent()
        assertEquals(password, controller.state.value.turns.last().secret)
        assertTrue(controller.answerSecret("hunter2"))
        assertEquals(listOf("srq-7" to "hunter2"), answers)
        assertNull(controller.state.value.turns.last().secret)
        controller.newChat()
    }

    @Test
    fun `an undelivered answer keeps the sheet open`() = runTest {
        val answers = mutableListOf<Pair<String, String>>()
        val controller = TypedChatController(askingPort(answers, delivered = false), this)
        controller.edit("upgrade")
        controller.send()
        runCurrent()
        assertFalse(controller.answerSecret("hunter2"))
        assertEquals(password, controller.state.value.turns.last().secret)
        controller.newChat()
    }

    @Test
    fun `an empty value declines the request`() = runTest {
        val answers = mutableListOf<Pair<String, String>>()
        val controller = TypedChatController(askingPort(answers), this)
        controller.edit("upgrade")
        controller.send()
        runCurrent()
        assertTrue(controller.answerSecret(""))
        assertEquals(listOf("srq-7" to ""), answers)
        controller.newChat()
    }
}
