package com.karga.android.ui.chat

import com.karga.android.contract.Gateway
import com.karga.android.net.SentPicture
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BL-11: a turn is known by identity. A start names the turn by the id it runs under, or by the id its prompt went out
 * under ([TypedChatUpdate.TurnStarted.sentAs]) when both have one: the turn on screen sent under that id is the one, it
 * takes the id it runs under now and keeps what it holds. So the join after a lost connection, which showed the phone's
 * own turn a second time and left the card on the copy that was not the running one, finds the one turn, and the
 * card's answer goes out. And a turn made on this phone is marked where it is made, never inferred.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatIdentityTest {

    /** The port as the screen sees it: a send under an id is answered by the test's updates; the watcher's are the test's too. */
    private class Port : TypedChatPort {
        val updates = MutableSharedFlow<TypedChatUpdate>(extraBufferCapacity = 16)
        val watching = MutableSharedFlow<TypedChatUpdate>(extraBufferCapacity = 16)
        val answers = mutableListOf<Pair<String, String>>()

        /** Whether the port can deliver an answer; when it cannot, the card must not claim one. */
        var delivers = true

        override fun send(text: String): Flow<TypedChatUpdate> = error("a message is sent under its id")

        override fun send(text: String, pictures: List<SentPicture>, id: String): Flow<TypedChatUpdate> = updates

        override fun watch(): Flow<TypedChatUpdate> = watching

        override fun answerQuestion(requestId: String, answer: String): Boolean {
            if (delivers) answers += requestId to answer
            return delivers
        }
    }

    @Test
    fun `a turn made on this phone is marked where it is made, and one read from rows is not`() = runTest {
        val port = Port()
        val controller = TypedChatController(port, backgroundScope)
        controller.edit("Hi")
        controller.send()
        runCurrent()
        assertTrue("marked as it is made", controller.state.value.turns.single().madeHere)
        val id = controller.id()

        // a turn of another device's, seen from its start, goes before the phone's waiting prompt and is not the phone's making
        port.watching.emit(TypedChatUpdate.TurnStarted("t7", "From the Mac", "", own = false))
        runCurrent()
        assertEquals(listOf("From the Mac", "Hi"), controller.state.value.turns.map { it.prompt })
        assertEquals(false, controller.state.value.turns.first().madeHere)

        // the rows hold an older turn and no word of the other device's, which is still shown running: that one goes with
        // the rows (they say nothing runs); the phone's own stays, marked, and is not inferred from what it holds
        val old = TypedChatTurn("Hi", "Hello", status = TypedChatTurn.Status.Complete, sentAs = "old-0")
        controller.resync(ChatResync(turns = listOf(old), running = false, askedAt = System.nanoTime(), ids = Gateway.ResumeIds(emptyList(), listOf(listOf("old-0"))), turnIds = listOf(listOf("old-0"))))
        runCurrent()
        assertEquals(listOf("Hi", "Hi"), controller.state.value.turns.map { it.prompt })
        assertEquals("old-0", controller.state.value.turns.first().sentAs)
        assertEquals(false, controller.state.value.turns.first().madeHere)
        assertEquals("made here: it stays, though no row holds it", true, controller.state.value.turns.last().madeHere)

        // a row holds the phone's message: the turn is the row's now, unmarked; the submission and the wire text, which
        // the screen keeps for Retry, are the phone's still
        val mine = TypedChatTurn("Hi", "Hi there", status = TypedChatTurn.Status.Complete, sentAs = id)
        controller.resync(ChatResync(turns = listOf(old, mine), running = false, askedAt = System.nanoTime(), ids = Gateway.ResumeIds(emptyList(), listOf(listOf("old-0"), listOf(id))), turnIds = listOf(listOf("old-0"), listOf(id))))
        runCurrent()
        assertEquals(listOf("old-0", id), controller.state.value.turns.map { it.sentAs })
        assertEquals("Hi there", controller.state.value.turns.last().reply)
        assertEquals(TypedChatTurn.Status.Complete, controller.state.value.turns.last().status)
        assertEquals(Submission(id, admitted = true), controller.state.value.turns.last().submission)
        assertEquals(false, controller.state.value.turns.last().madeHere)
    }

    private val question = TurnQuestion(requestId = "srq-91", question = "Which colour?", options = listOf("Blue", "Green"))

    /** The phone's own turn as it is while the bot waits on its question: the tool call done, the card up. */
    private suspend fun TestScope.questionUp(port: Port): TypedChatController {
        val controller = TypedChatController(port, backgroundScope)
        controller.edit("Hi")
        controller.send()
        runCurrent()
        port.updates.emit(TypedChatUpdate.ToolStarted(ToolCall(kind = ToolCall.Kind.Terminal, title = "df -h", target = "df -h", running = false, id = "tc1")))
        port.updates.emit(TypedChatUpdate.QuestionAsked(question))
        runCurrent()
        return controller
    }

    private fun TypedChatController.id(): String = state.value.turns.single().submission!!.id

    @Test
    fun `a start that names the message by its id is the turn on screen, not a second copy`() = runTest {
        val port = Port()
        val controller = questionUp(port)
        val id = controller.id()
        // the join after a lost connection: the rows named the turn that runs, by the id its prompt went out under
        port.watching.emit(TypedChatUpdate.TurnStarted("joined", "Hi", "", own = false, sentAs = id))
        runCurrent()
        val turn = controller.state.value.turns.single()
        assertEquals(1, controller.state.value.turns.size)
        assertEquals("it takes the id it runs under now", "joined", turn.turnId)
        assertEquals("joined", controller.state.value.runningTurnId)
        assertEquals("and keeps what it holds: its tool, its card", listOf("tc1"), turn.tools.map { it.id })
        assertEquals(question, turn.question)
        assertEquals(id, turn.sentAs)
    }

    @Test
    fun `the answer given after the join goes out once, and the card shows it`() = runTest {
        val port = Port()
        val controller = questionUp(port)
        port.watching.emit(TypedChatUpdate.TurnStarted("joined", "Hi", "", own = false, sentAs = controller.id()))
        runCurrent()
        controller.answerQuestion("Blue")
        assertEquals(listOf("srq-91" to "Blue"), port.answers)
        assertEquals("Blue", controller.state.value.turns.single().question?.answer)
        // the card is answered: a second tap sends nothing
        controller.answerQuestion("Green")
        assertEquals(1, port.answers.size)
    }

    @Test
    fun `an answer that cannot go out after the join leaves the card unanswered`() = runTest {
        val port = Port()
        val controller = questionUp(port)
        port.watching.emit(TypedChatUpdate.TurnStarted("joined", "Hi", "", own = false, sentAs = controller.id()))
        runCurrent()
        port.delivers = false
        controller.answerQuestion("Blue")
        assertEquals(emptyList<Pair<String, String>>(), port.answers)
        assertNull(controller.state.value.turns.single().question?.answer)
    }

    @Test
    fun `the phone's own start is the turn sent under that id, wherever it stands, else the last`() = runTest {
        val port = Port()
        val controller = questionUp(port)
        val id = controller.id()
        port.updates.emit(TypedChatUpdate.TurnStarted("joined:1", "", "", own = true, sentAs = id))
        runCurrent()
        // a later turn of another device's, shown from the rows, stands after it
        port.watching.emit(TypedChatUpdate.TurnStarted("t5", "From the Mac", "", own = false))
        runCurrent()
        assertEquals(listOf(id, null), controller.state.value.turns.map { it.sentAs })

        // the start names the phone's message by its id: that turn is found, not the last one
        port.watching.emit(TypedChatUpdate.TurnStarted("joined", "Hi", "so far", own = true, sentAs = id))
        runCurrent()
        val turns = controller.state.value.turns
        assertEquals(2, turns.size)
        assertEquals("joined", turns.first().turnId)
        assertEquals("so far", turns.first().reply)
        assertEquals("t5", turns.last().turnId)
        assertEquals("joined", controller.state.value.runningTurnId)

        // with no id to find it by, the phone's own start is the last turn, as before
        port.watching.emit(TypedChatUpdate.TurnStarted("t6", "", "", own = true))
        runCurrent()
        assertEquals("t6", controller.state.value.turns.last().turnId)
    }
}
