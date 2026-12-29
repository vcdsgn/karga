package com.karga.android.ui.chat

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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * After a reconnect the server's word on the open chat settles a reply the live stream never heard end
 * (V, 2026-11-26: the phone slept through the end of a long reply and the chat stayed on its spinners).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatResyncTest {

    private val resyncs = MutableSharedFlow<ChatResync>(extraBufferCapacity = 4)

    /** A reply that started one tool and then heard nothing more: the socket went away. */
    private val port = object : TypedChatPort {
        override fun send(text: String): Flow<TypedChatUpdate> = flow {
            emit(TypedChatUpdate.Delta("Looking at the designs."))
            emit(TypedChatUpdate.ToolStarted(ToolCall(ToolCall.Kind.File, "Vision analyze", "cover.png", running = true, id = "t1")))
            awaitCancellation()
        }

        override val resyncs: Flow<ChatResync> = this@TypedChatResyncTest.resyncs
    }

    private fun TestScope.sending(prompt: String): TypedChatController {
        val controller = TypedChatController(port, backgroundScope)
        controller.edit(prompt)
        controller.send()
        runCurrent()
        assertTrue(controller.state.value.busy)
        return controller
    }

    private fun done(prompt: String, reply: String) = TypedChatTurn(prompt, reply, TypedChatTurn.Status.Complete)

    @Test
    fun `a reply the server finished while the phone was away ends with the server's text and no spinner`() = runTest {
        val controller = sending("Build the landing page")
        val asked = System.nanoTime()
        resyncs.emit(ChatResync(listOf(done("Hi", "Hello"), done("Build the landing page", "The draft is ready.")), running = false, askedAt = asked))
        runCurrent()
        val state = controller.state.value
        assertFalse(state.busy)
        assertEquals("The draft is ready.", state.turns.last().reply)
        assertTrue(state.turns.last().tools.none { it.running })
        assertEquals(2, state.turns.size)
    }

    @Test
    fun `a reply still running on the server is left to its stream`() = runTest {
        val controller = sending("Build the landing page")
        resyncs.emit(ChatResync(listOf(done("Build the landing page", "")), running = true, askedAt = System.nanoTime()))
        runCurrent()
        assertTrue(controller.state.value.busy)
        assertEquals("Looking at the designs.", controller.state.value.turns.last().reply)
    }

    @Test
    fun `a prompt the server never received ends as interrupted and keeps its text for Retry`() = runTest {
        val controller = sending("Build the landing page")
        resyncs.emit(ChatResync(listOf(done("Hi", "Hello")), running = false, askedAt = System.nanoTime()))
        runCurrent()
        val last = controller.state.value.turns.last()
        assertFalse(controller.state.value.busy)
        assertEquals("Build the landing page", last.prompt)
        assertEquals(TypedChatTurn.Status.Interrupted, last.status)
        assertTrue(last.tools.none { it.running })
    }

    /** BL-71, karga #32: the compaction left the prompt in no row, and the reply that ended read as a message the server lost. */
    @Test
    fun `a turn compacted while the phone was away comes back with its reply, without Retry`() = runTest {
        val controller = sending("Build the landing page")
        val row = TypedChatTurn("", "The draft is ready.", TypedChatTurn.Status.Complete, notices = listOf("[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns."))
        resyncs.emit(ChatResync(listOf(row), running = false, askedAt = System.nanoTime()))
        runCurrent()
        val turn = controller.state.value.turns.single()
        assertFalse(controller.state.value.busy)
        assertEquals(TypedChatTurn.Status.Complete, turn.status)
        assertEquals("Build the landing page", turn.prompt)
        assertEquals("Looking at the designs.\n\nThe draft is ready.", turn.reply)
        assertTrue(turn.tools.none { it.running })
    }

    @Test
    fun `the same after the socket's end had already called it interrupted`() = runTest {
        val controller = sending("Build the landing page")
        resyncs.emit(ChatResync(turns = null, running = false, askedAt = System.nanoTime()))
        runCurrent()
        assertEquals(TypedChatTurn.Status.Interrupted, controller.state.value.turns.last().status)
        val row = TypedChatTurn("", "The draft is ready.", TypedChatTurn.Status.Complete, notices = listOf("[CONTEXT COMPACTION — REFERENCE ONLY] Earlier turns."))
        resyncs.emit(ChatResync(listOf(row), running = false, askedAt = System.nanoTime()))
        runCurrent()
        assertEquals(listOf(TypedChatTurn.Status.Complete), controller.state.value.turns.map { it.status })
    }

    @Test
    fun `an answer asked for before the turn began does not end it`() = runTest {
        val asked = System.nanoTime()
        val controller = sending("Build the landing page")
        resyncs.emit(ChatResync(listOf(done("Hi", "Hello")), running = false, askedAt = asked))
        runCurrent()
        assertTrue(controller.state.value.busy)
    }

    @Test
    fun `a backend restart ends a spinning reply as interrupted`() = runTest {
        val controller = sending("Build the landing page")
        resyncs.emit(ChatResync(turns = null, running = false, askedAt = System.nanoTime()))
        runCurrent()
        assertFalse(controller.state.value.busy)
        assertEquals(TypedChatTurn.Status.Interrupted, controller.state.value.turns.last().status)
    }

    @Test
    fun `an idle chat shows turns it missed and leaves an up-to-date one alone`() = runTest {
        val controller = TypedChatController(port, backgroundScope)
        runCurrent() // the controller is listening before any reconnect, as in the app
        val server =listOf(done("Hi", "Hello"), done("Build the landing page", "The draft is ready."))
        resyncs.emit(ChatResync(server, running = false, askedAt = System.nanoTime()))
        runCurrent()
        assertEquals(server, controller.state.value.turns)
        resyncs.emit(ChatResync(server.take(1), running = false, askedAt = System.nanoTime()))
        runCurrent()
        assertEquals(server, controller.state.value.turns)
    }

    private val approval = TurnApproval("srq-9", "rm -rf build", "Deletes the build folder", allowSession = true, allowAlways = false)

    /** The phone's own turn (named by the port, M2.0), in which the bot asks for an approval. */
    private fun asking(delivers: Boolean = false) = object : TypedChatPort {
        override fun send(text: String): Flow<TypedChatUpdate> = flow {
            emit(TypedChatUpdate.TurnStarted("t9", "", "", own = true))
            emit(TypedChatUpdate.Delta("About to clean up."))
            emit(TypedChatUpdate.ApprovalAsked(approval))
            awaitCancellation()
        }

        override fun answer(requestId: String, answer: TurnApprovalAnswer): Boolean = delivers

        override val resyncs: Flow<ChatResync> = this@TypedChatResyncTest.resyncs
    }

    private fun TestScope.ownTurnAsking(delivers: Boolean = false): TypedChatController {
        val controller = TypedChatController(asking(delivers), backgroundScope)
        controller.edit("Clean up")
        controller.send()
        runCurrent()
        assertTrue(controller.state.value.busy)
        assertEquals(approval, controller.state.value.turns.last().approval)
        return controller
    }

    /**
     * karga #22: a question is in no transcript. The reconnect re-attached the chat from the rows, and the turn came
     * back without the card to answer (V, 2026-12-14: "only Thinking, nothing to answer"). The card travels with them.
     */
    @Test
    fun `a question the server still waits for is on the running turn after the reconnect took its rows`() = runTest {
        val controller = ownTurnAsking()
        val running = TypedChatTurn("Clean up", "About to clean up.", TypedChatTurn.Status.Sending, turnId = "t9")
        resyncs.emit(
            ChatResync(
                turns = listOf(done("Hi", "Hello"), running),
                running = true,
                askedAt = System.nanoTime(),
                waiting = listOf(TypedChatUpdate.ApprovalAsked(approval)),
            ),
        )
        runCurrent()
        assertTrue(controller.state.value.busy)
        assertEquals("the turn the rows name is the running one", "t9", controller.state.value.runningTurnId)
        assertEquals("and the card is on it", approval, controller.state.value.turns.last().approval)
    }

    /** karga #22: a request the server no longer lists was answered elsewhere, timed out or withdrawn while the phone was away. */
    @Test
    fun `a question the server no longer waits for comes down with the reconnect`() = runTest {
        val controller = ownTurnAsking()
        resyncs.emit(ChatResync(turns = null, running = true, askedAt = System.nanoTime(), waiting = emptyList()))
        runCurrent()
        assertTrue("the reply is left to its stream", controller.state.value.busy)
        assertEquals("About to clean up.", controller.state.value.turns.last().reply)
        assertEquals(null, controller.state.value.turns.last().approval)
    }

    /** karga #22: a port that learned nothing about the server's requests leaves the cards the screen has. */
    @Test
    fun `what the port says nothing about leaves the cards as they are`() = runTest {
        val controller = ownTurnAsking()
        resyncs.emit(ChatResync(turns = null, running = true, askedAt = System.nanoTime()))
        runCurrent()
        assertEquals(approval, controller.state.value.turns.last().approval)
    }

    /** karga #22: answered a moment before the reconnect, its answer on the way: the card is not put up unanswered again. */
    @Test
    fun `a card answered just before keeps its answer`() = runTest {
        val controller = ownTurnAsking(delivers = true)
        controller.answerApproval(TurnApprovalAnswer.Once)
        assertEquals(TurnApprovalAnswer.Once, controller.state.value.turns.last().approval?.answered)
        resyncs.emit(ChatResync(turns = null, running = true, askedAt = System.nanoTime(), waiting = listOf(TypedChatUpdate.ApprovalAsked(approval))))
        runCurrent()
        assertEquals(TurnApprovalAnswer.Once, controller.state.value.turns.last().approval?.answered)
    }

    /** A turn that is ending, or a prompt waiting in the queue, takes no card. */
    @Test
    fun `a reconnect that ends the turn leaves no card to answer`() = runTest {
        val controller = ownTurnAsking()
        resyncs.emit(
            ChatResync(turns = listOf(done("Clean up", "Cleaned.")), running = false, askedAt = System.nanoTime(), waiting = listOf(TypedChatUpdate.ApprovalAsked(approval))),
        )
        runCurrent()
        assertFalse(controller.state.value.busy)
        assertEquals(null, controller.state.value.turns.last().approval)
    }

    // ── karga #29: a message is drawn once ───────────────────────────────────────────────────────────

    /**
     * karga #29: the prompt ran and ended while this phone was not listening, and another turn followed it on the
     * server. The screen showed the prompt a second time, as interrupted, under the turn that took its place.
     */
    @Test
    fun `a prompt the server finished, with a turn after it, is not kept as a second bubble`() = runTest {
        val controller = sending("Build the landing page")
        resyncs.emit(
            ChatResync(
                listOf(done("Hi", "Hello"), done("Build the landing page", "The draft is ready."), done("From the Mac", "Ship it")),
                running = false,
                askedAt = System.nanoTime(),
            ),
        )
        runCurrent()
        val state = controller.state.value
        assertFalse(state.busy)
        assertEquals(listOf("Hi", "Build the landing page", "From the Mac"), state.turns.map { it.prompt })
        assertEquals("the reply is the server's, ended", "The draft is ready.", state.turns[1].reply)
        assertEquals(TypedChatTurn.Status.Complete, state.turns[1].status)
    }

    /** The guard stays: "yes" and "go on" repeat in a chat, and a prompt the server never received keeps its bubble for Retry. */
    @Test
    fun `a prompt the server never received is kept when an earlier turn asked the same`() = runTest {
        val controller = TypedChatController(port, backgroundScope)
        runCurrent()
        resyncs.emit(ChatResync(listOf(done("yes", "Done")), running = false, askedAt = System.nanoTime()))
        runCurrent()
        controller.edit("yes")
        controller.send()
        runCurrent()
        assertTrue(controller.state.value.busy)
        resyncs.emit(ChatResync(listOf(done("yes", "Done"), done("From the Mac", "Later")), running = false, askedAt = System.nanoTime()))
        runCurrent()
        val state = controller.state.value
        assertFalse(state.busy)
        assertEquals("the prompt never received stays for Retry", listOf("yes", "From the Mac", "yes"), state.turns.map { it.prompt })
        assertEquals(TypedChatTurn.Status.Interrupted, state.turns.last().status)
    }

    /** karga #29: a turn that streamed nothing (one the bot sent as one final message) shows the text its complete carries. */
    @Test
    fun `a turn that streamed nothing shows the text its complete carries`() = runTest {
        val updates = MutableSharedFlow<TypedChatUpdate>(extraBufferCapacity = 8)
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String): Flow<TypedChatUpdate> = updates
            override val resyncs: Flow<ChatResync> = this@TypedChatResyncTest.resyncs
        }, backgroundScope)
        runCurrent()
        controller.edit("Status?")
        controller.send()
        runCurrent()
        updates.emit(TypedChatUpdate.TurnStarted("t5", "Status?", "", own = true))
        updates.emit(TypedChatUpdate.Reply("All good."))
        runCurrent()
        assertEquals("All good.", controller.state.value.turns.last().reply)
        assertTrue("the turn runs until its end says otherwise", controller.state.value.busy)
        updates.emit(TypedChatUpdate.Complete)
        runCurrent()
        assertEquals(TypedChatTurn("Status?", "All good.", TypedChatTurn.Status.Complete, turnId = "t5", wire = "Status?", madeHere = true), controller.state.value.turns.last().copy(sentAs = null))
    }

    /** A reply that streamed is whole already (the complete's text is the last part alone when commentary came first). */
    @Test
    fun `a reply that streamed keeps its own text when the complete carries it`() = runTest {
        val updates = MutableSharedFlow<TypedChatUpdate>(extraBufferCapacity = 8)
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String): Flow<TypedChatUpdate> = updates
            override val resyncs: Flow<ChatResync> = this@TypedChatResyncTest.resyncs
        }, backgroundScope)
        runCurrent()
        controller.edit("Status?")
        controller.send()
        runCurrent()
        updates.emit(TypedChatUpdate.TurnStarted("t6", "Status?", "", own = true))
        updates.emit(TypedChatUpdate.Delta("Let me check.The ans"))
        updates.emit(TypedChatUpdate.Reply("The answer is fine."))
        updates.emit(TypedChatUpdate.Complete)
        runCurrent()
        assertEquals("Let me check.The ans", controller.state.value.turns.last().reply)
    }

    /** BL-95: pieces that never came leave a hole; the text the server ends the reply with fills it, and touches no other text. */
    @Test
    fun `a reply with a hole is made whole by the text it ends with`() {
        val whole = "The bridge closed at six. A tram derailed on line four. The ferry ran late."
        fun turn(reply: String, vararg marks: TurnMark) = TypedChatTurn("Hi", reply, turnId = "t", timeline = marks.toList())
        // in the middle, at the end, in two places
        assertEquals(whole, turn("The bridge closed at six. The ferry ran late.").wholeBy(whole).reply)
        assertEquals(whole, turn("The bridge closed at six. A tram").wholeBy(whole).reply)
        assertEquals(whole, turn("The bridge closed at six. tram derailed on four. ran late.").wholeBy("$whole\n").reply)
        // the commentary before a tool call stays, and the text after it is made whole
        val spoken = "Let me look."
        val after = turn("$spoken\n\nThe bridge closed at six. The ferry ran late.", TurnMark(spoken.length, toolId = "c1")).wholeBy(whole)
        assertEquals("$spoken\n\n$whole", after.reply)
        assertEquals(listOf(TurnMark(spoken.length, toolId = "c1")), after.timeline)
        // whole already, another text, the end of one that a steered message cut, nothing after the last tool call
        val untouched = listOf(
            turn(whole), turn("Another answer altogether."), turn("Let me check.The bridge closed"),
            turn(whole, TurnMark(26, steer = 0)), turn(spoken, TurnMark(spoken.length, toolId = "c1")),
        )
        untouched.forEach { assertEquals(it, it.wholeBy(whole)) }
    }

    @Test
    fun `a running reply that lost pieces is whole when its turn ends`() = runTest {
        val updates = MutableSharedFlow<TypedChatUpdate>(extraBufferCapacity = 8)
        val controller = TypedChatController(object : TypedChatPort {
            override fun send(text: String): Flow<TypedChatUpdate> = updates
            override val resyncs: Flow<ChatResync> = this@TypedChatResyncTest.resyncs
        }, backgroundScope)
        runCurrent()
        controller.edit("Status?")
        controller.send()
        runCurrent()
        updates.emit(TypedChatUpdate.TurnStarted("t7", "Status?", "", own = true))
        updates.emit(TypedChatUpdate.Delta("The bridge closed at six. "))
        updates.emit(TypedChatUpdate.Delta("The ferry ran late."))
        updates.emit(TypedChatUpdate.Reply("The bridge closed at six. A tram derailed. The ferry ran late."))
        updates.emit(TypedChatUpdate.Complete)
        runCurrent()
        assertEquals("The bridge closed at six. A tram derailed. The ferry ran late.", controller.state.value.turns.last().reply)
        assertEquals(TypedChatTurn.Status.Complete, controller.state.value.turns.last().status)
    }

    /**
     * BL-03: a resync that ends the reply on screen (the server's rows say it is over) lets the message that waited
     * behind it go, whether or not the answer says what the server still waits for. The release was made only with a
     * list of waiting cards, and a resync without one left the waiting message on the phone until something else ended
     * a turn.
     */
    @Test
    fun `a resync that ends the reply lets the next waiting message go, with no word of what waits`() = runTest {
        val port = object : TypedChatPort {
            val sent = mutableListOf<String>()
            override fun send(text: String): Flow<TypedChatUpdate> = flow {
                sent += text
                emit(TypedChatUpdate.TurnStarted(text, text, "", own = true))
                awaitCancellation()
            }

            override val resyncs: Flow<ChatResync> = this@TypedChatResyncTest.resyncs
        }
        val controller = TypedChatController(port, backgroundScope)
        runCurrent()
        controller.edit("First")
        controller.send()
        runCurrent()
        controller.edit("Second")
        controller.send()
        runCurrent()
        assertEquals(listOf("Second"), controller.state.value.waiting.map { it.text })

        resyncs.emit(ChatResync(listOf(done("First", "Done.")), running = false, askedAt = System.nanoTime()))
        runCurrent()
        assertEquals("the waiting message went as the next turn", listOf("First", "Second"), port.sent)
        assertEquals("the server's rows ended the one before", done("First", "Done."), controller.state.value.turns.first())
        assertTrue("the second runs", controller.state.value.busy)
        // and a message typed behind the second waits for it, as before
        controller.edit("Third")
        controller.send()
        runCurrent()
        assertEquals(listOf("Third"), controller.state.value.waiting.map { it.text })
    }
}

