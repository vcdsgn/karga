package com.karga.android.ui.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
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
 * A turn another device started is shown live on this phone while the chat is open (M2.0, A4): the prompt row comes
 * from the server (no event carries another device's text, M0's F-B), the reply streams as if the phone had asked,
 * Stop works, and the phone's own prompt queued behind it is never fed the other device's text.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatForeignTurnTest {

    private val resyncs = MutableSharedFlow<ChatResync>(extraBufferCapacity = 8)

    /** What the port's `watch` delivers, in order; the test pushes into it. */
    private val watched = MutableSharedFlow<TypedChatUpdate>(extraBufferCapacity = 16)

    private var interrupts = 0
    private var approvalsAnswered = 0
    private var questionsAnswered = 0

    private fun port(own: Flow<TypedChatUpdate> = flow { awaitCancellation() }) = object : TypedChatPort {
        override fun send(text: String): Flow<TypedChatUpdate> = own
        override val resyncs: Flow<ChatResync> = this@TypedChatForeignTurnTest.resyncs
        override fun watch(): Flow<TypedChatUpdate> = this@TypedChatForeignTurnTest.watched
        override suspend fun interrupt(): Boolean { interrupts++; return true }
        override fun answer(requestId: String, answer: TurnApprovalAnswer): Boolean { approvalsAnswered++; return true }
        override fun answerQuestion(requestId: String, answer: String): Boolean { questionsAnswered++; return true }
    }

    /** The controller, with its collectors subscribed: the first resync is not to be lost before they are. */
    private fun TestScope.open(own: Flow<TypedChatUpdate> = flow { awaitCancellation() }): TypedChatController {
        val controller = TypedChatController(port(own), backgroundScope)
        runCurrent()
        return controller
    }

    @Test
    fun `an approval answer Hermes did not take leaves the card open again`() = runTest {
        val controller = open(flow {
            emit(TypedChatUpdate.ApprovalAsked(TurnApproval("srq-9", "ls", "Lists the folder", allowSession = true, allowAlways = false)))
            awaitCancellation()
        })
        controller.edit("List the folder")
        controller.send()
        runCurrent()
        controller.answerApproval(TurnApprovalAnswer.Once)
        assertEquals(TurnApprovalAnswer.Once, controller.state.value.turns.last().approval?.answered)
        watched.emit(TypedChatUpdate.AnswerRefused("srq-9"))
        runCurrent()
        assertNull("the card asks again", controller.state.value.turns.last().approval?.answered)
    }

    @Test
    fun `a card on another device's turn behind the phone's queued prompt is answered on that turn`() = runTest {
        val controller = open()
        resyncs.emit(ChatResync(listOf(done("Hi", "Hello")), running = false, askedAt = System.nanoTime()))
        runCurrent()
        controller.edit("Phone prompt")
        controller.send()
        runCurrent()
        watched.emit(TypedChatUpdate.TurnStarted("t11", "From the Mac", "", own = false))
        watched.emit(TypedChatUpdate.QuestionAsked(TurnQuestion("srq-11", "Which folder?", listOf("A", "B"))))
        runCurrent()
        controller.answerQuestion("A")
        val turns = controller.state.value.turns
        assertEquals("A", turns[1].question?.answer)
        assertNull("the phone's own turn has no card", turns[2].question)
        assertEquals(1, questionsAnswered)
    }

    private fun done(prompt: String, reply: String) = TypedChatTurn(prompt, reply, TypedChatTurn.Status.Complete)
    private fun running(prompt: String, reply: String, turnId: String) =
        TypedChatTurn(prompt, reply, TypedChatTurn.Status.Sending, turnId = turnId)

    @Test
    fun `a tool call the screen already holds is not shown twice`() = runTest {
        val controller = open()
        val check = ToolCall(ToolCall.Kind.Terminal, "restic check", "backup", running = true, id = "c1")
        resyncs.emit(
            ChatResync(
                turns = listOf(TypedChatTurn("Check the backup", "Look", TypedChatTurn.Status.Sending, tools = listOf(check), turnId = "t1")),
                running = true, askedAt = System.nanoTime(), runningPrompt = "Check the backup",
            ),
        )
        runCurrent()
        watched.emit(TypedChatUpdate.TurnStarted("t1", "Check the backup", "Look", own = false))
        // the call's start comes again (a replayed event beside the live one): the server's id says it is the same call
        watched.emit(TypedChatUpdate.ToolStarted(check))
        watched.emit(TypedChatUpdate.ToolStarted(ToolCall(ToolCall.Kind.File, "Read", "plan.txt", running = true, id = "c2")))
        runCurrent()
        val tools = controller.state.value.turns.last().tools
        assertEquals(listOf("c1", "c2"), tools.map { it.id })
    }

    @Test
    fun `joining mid-turn shows the running turn with its text so far, and the reply goes on from there`() = runTest {
        val controller = open()
        // the port resumes the chat first: the server's rows, the running turn marked
        resyncs.emit(
            ChatResync(
                turns = listOf(done("Hi", "Hello"), running("Check the backup", "Look", "t1")),
                running = true, askedAt = System.nanoTime(), runningPrompt = "Check the backup",
            ),
        )
        runCurrent()
        var state = controller.state.value
        assertTrue("the reply on the server is running here too", state.busy)
        assertEquals("Look", state.turns.last().reply)

        watched.emit(TypedChatUpdate.TurnStarted("t1", "Check the backup", "Look", own = false))
        watched.emit(TypedChatUpdate.Delta("ing", offset = 4))
        watched.emit(TypedChatUpdate.ToolStarted(ToolCall(ToolCall.Kind.Terminal, "restic check", "backup", running = true, id = "c1")))
        runCurrent()
        state = controller.state.value
        assertEquals(2, state.turns.size)
        assertEquals("Looking", state.turns.last().reply)
        assertEquals(1, state.turns.last().tools.size)

        watched.emit(TypedChatUpdate.Complete)
        runCurrent()
        state = controller.state.value
        assertFalse(state.busy)
        assertEquals(TypedChatTurn.Status.Complete, state.turns.last().status)
        assertEquals("Looking", state.turns.last().reply)
        assertTrue(state.turns.last().tools.none { it.running })
    }

    @Test
    fun `a turn another device started while this phone is idle is shown live and can be stopped`() = runTest {
        val controller = open()
        resyncs.emit(ChatResync(listOf(done("Hi", "Hello")), running = false, askedAt = System.nanoTime()))
        runCurrent()

        watched.emit(TypedChatUpdate.TurnStarted("t2", "From the Mac", "", own = false))
        watched.emit(TypedChatUpdate.Delta("Working"))
        runCurrent()
        var state = controller.state.value
        assertEquals(listOf("Hi", "From the Mac"), state.turns.map { it.prompt })
        assertTrue(state.busy)
        assertEquals("Working", state.turns.last().reply)

        // the server's rows arrive a moment later: the same running turn, with its text so far
        resyncs.emit(
            ChatResync(listOf(done("Hi", "Hello"), running("From the Mac", "Working", "t2")), running = true, askedAt = System.nanoTime(), runningPrompt = "From the Mac"),
        )
        runCurrent()
        assertEquals(2, controller.state.value.turns.size)

        controller.stop()
        runCurrent()
        state = controller.state.value
        assertEquals(TypedChatTurn.Status.Interrupted, state.turns.last().status)
        assertEquals("Working", state.turns.last().reply)
        assertEquals("Hermes is asked to stop the other device's turn", 1, interrupts)
    }

    @Test
    fun `the phone's prompt queued behind another device's turn is never fed that turn's text`() = runTest {
        val ownStarts = CompletableDeferred<Unit>()
        val own = flow {
            ownStarts.await()
            emit(TypedChatUpdate.TurnStarted("t4", "Phone prompt", "", own = true))
            emit(TypedChatUpdate.Delta("The phone's own reply"))
            emit(TypedChatUpdate.Complete)
            awaitCancellation()
        }
        val controller = open(own)
        resyncs.emit(ChatResync(listOf(done("Hi", "Hello")), running = false, askedAt = System.nanoTime()))
        runCurrent()
        controller.edit("Phone prompt")
        controller.send()
        runCurrent()
        assertEquals("Phone prompt", controller.state.value.turns.last().prompt)

        // the other device's turn starts while the phone's prompt waits in the queue
        watched.emit(TypedChatUpdate.TurnStarted("t3", "From the Mac", "", own = false))
        watched.emit(TypedChatUpdate.Delta("The Mac's reply"))
        runCurrent()
        var turns = controller.state.value.turns
        assertEquals(listOf("Hi", "From the Mac", "Phone prompt"), turns.map { it.prompt })
        assertEquals("The Mac's reply", turns[1].reply)
        assertEquals("the phone's own turn has none of it", "", turns[2].reply)

        // the server's rows: the running turn, then the phone's prompt still queued
        resyncs.emit(
            ChatResync(
                turns = listOf(done("Hi", "Hello"), running("From the Mac", "The Mac's reply", "t3"), TypedChatTurn("Phone prompt", "", TypedChatTurn.Status.Sending)),
                running = true, askedAt = System.nanoTime(), runningPrompt = "From the Mac", queuedPrompt = "Phone prompt",
            ),
        )
        watched.emit(TypedChatUpdate.Complete)
        runCurrent()
        turns = controller.state.value.turns
        assertEquals(TypedChatTurn.Status.Complete, turns[1].status)
        assertEquals("the phone's prompt still waits", TypedChatTurn.Status.Sending, turns[2].status)
        assertTrue(controller.state.value.busy)

        // then the phone's turn starts and streams into the phone's own turn
        ownStarts.complete(Unit)
        runCurrent()
        turns = controller.state.value.turns
        assertEquals(3, turns.size)
        assertEquals("The phone's own reply", turns[2].reply)
        assertEquals(TypedChatTurn.Status.Complete, turns[2].status)
        assertFalse(controller.state.value.busy)
    }

    @Test
    fun `a resync that says nothing runs keeps a queued prompt the server still holds, and one it does not hold is the port's still`() = runTest {
        val controller = open()
        resyncs.emit(ChatResync(listOf(done("Hi", "Hello")), running = false, askedAt = System.nanoTime()))
        runCurrent()
        controller.edit("Phone prompt")
        controller.send()
        runCurrent()
        val asked = System.nanoTime()
        val submission = controller.state.value.turns.last().submission

        resyncs.emit(ChatResync(listOf(done("Hi", "Hello"), TypedChatTurn("Phone prompt", "", TypedChatTurn.Status.Sending)), running = false, askedAt = asked, queuedPrompt = "Phone prompt"))
        runCurrent()
        assertEquals("still waiting", TypedChatTurn.Status.Sending, controller.state.value.turns.last().status)

        resyncs.emit(ChatResync(listOf(done("Hi", "Hello")), running = false, askedAt = asked))
        runCurrent()
        // BL-11: nothing of an answer came, so the message is the port's still: it goes again under its id (the port's
        // tests), and rows that do not hold it do not end it
        assertEquals("the port's still, sent again under its id", TypedChatTurn.Status.Sending, controller.state.value.turns.last().status)
        assertEquals("Phone prompt", controller.state.value.turns.last().prompt)
        assertEquals(submission, controller.state.value.turns.last().submission)
    }

    @Test
    fun `stale deltas are dropped and a gap is left to the server's rows`() = runTest {
        val controller = open()
        watched.emit(TypedChatUpdate.TurnStarted("t6", "From the Mac", "Look", own = false))
        watched.emit(TypedChatUpdate.Delta("old", offset = 1))
        watched.emit(TypedChatUpdate.Delta("ing", offset = 4))
        watched.emit(TypedChatUpdate.Delta("ahead of a gap", offset = 40))
        runCurrent()
        assertEquals("Looking", controller.state.value.turns.last().reply)
    }

    @Test
    fun `a card raised during another device's turn is answered here and a withdrawal closes it`() = runTest {
        val controller = open()
        watched.emit(TypedChatUpdate.TurnStarted("t7", "From the Mac", "", own = false))
        watched.emit(TypedChatUpdate.ApprovalAsked(TurnApproval("srq-7", "rm -rf build", "Deletes the build folder", allowSession = true, allowAlways = false)))
        runCurrent()
        assertTrue(controller.state.value.turns.last().approval != null)
        controller.answerApproval(TurnApprovalAnswer.Once)
        assertEquals("the answer goes to the port", 1, approvalsAnswered)
        assertEquals(TurnApprovalAnswer.Once, controller.state.value.turns.last().approval?.answered)

        watched.emit(TypedChatUpdate.Withdrawn("srq-7"))
        runCurrent()
        assertNull("an answered card stays answered; nothing pending is left", controller.state.value.turns.last().approval?.takeIf { it.answered == null })
    }

    @Test
    fun `a pending question on another device's turn is withdrawn with it`() = runTest {
        val controller = open()
        watched.emit(TypedChatUpdate.TurnStarted("t8", "From the Mac", "", own = false))
        watched.emit(TypedChatUpdate.QuestionAsked(TurnQuestion("srq-8", "Which folder?", emptyList())))
        watched.emit(TypedChatUpdate.Withdrawn("srq-8"))
        runCurrent()
        assertNull(controller.state.value.turns.last().question)
    }

    /**
     * The round of M2.0 (the Android finding): a turn another device started while the server was slow to say whose it
     * is was on screen without its prompt, and when it was interrupted before any content, the rows read at its end
     * were not applied, because a blank prompt matches none of them: no row at all. The server's rows are the truth.
     */
    @Test
    fun `a turn whose prompt the phone never learned takes the server's rows when it ends`() = runTest {
        val controller = open()
        resyncs.emit(ChatResync(listOf(done("Hi", "Hello")), running = false, askedAt = System.nanoTime()))
        runCurrent()
        // shown from its start without its prompt: the server did not answer in time
        watched.emit(TypedChatUpdate.TurnStarted("t12", "", "", own = false))
        runCurrent()
        assertTrue(controller.state.value.busy)

        // interrupted before any content; the port reads the rows once more, as after any turn it did not stream from its start
        watched.emit(TypedChatUpdate.Complete)
        runCurrent()
        resyncs.emit(
            ChatResync(listOf(done("Hi", "Hello"), TypedChatTurn("Desert sentences", "", TypedChatTurn.Status.Interrupted)), running = false, askedAt = System.nanoTime()),
        )
        runCurrent()
        assertEquals("the turn has its row", listOf("Hi", "Desert sentences"), controller.state.value.turns.map { it.prompt })
    }


    /** S5 (the review of M2.0): a review summary stays on the turn it followed, the running one; not on the turn before it, nor on the prompt waiting behind it. */
    @Test
    fun `a review notice stays on the turn it followed, not on the prompt waiting behind it`() = runTest {
        val controller = open()
        resyncs.emit(ChatResync(listOf(done("Hi", "Hello")), running = false, askedAt = System.nanoTime()))
        runCurrent()
        // another device's turn runs; the phone's own prompt waits behind it
        resyncs.emit(
            ChatResync(
                listOf(done("Hi", "Hello"), running("From the Mac", "Working", "t13"), TypedChatTurn("Phone prompt", "", TypedChatTurn.Status.Sending)),
                running = true, askedAt = System.nanoTime(), runningPrompt = "From the Mac", queuedPrompt = "Phone prompt",
            ),
        )
        runCurrent()
        assertEquals("t13", controller.state.value.runningTurnId)

        // the summary arrives before the turn's complete: it belongs to the turn still writing
        watched.emit(TypedChatUpdate.ReviewNotice("Checked twice."))
        runCurrent()
        val turns = controller.state.value.turns
        assertEquals(listOf("Checked twice."), turns[1].notices)
        assertTrue(turns[0].notices.isEmpty())
        assertTrue(turns[2].notices.isEmpty())
    }
}
