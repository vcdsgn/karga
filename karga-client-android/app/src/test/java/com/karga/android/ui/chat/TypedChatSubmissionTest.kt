package com.karga.android.ui.chat

import com.karga.android.net.OutboundMessage
import com.karga.android.net.SentPicture
import com.karga.android.ui.karga.chat.KargaAttachKind
import com.karga.android.ui.karga.chat.KargaAttachState
import com.karga.android.ui.karga.chat.KargaChatCopy
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BL-11, the controller's half: a message has an identity from the tap, which it keeps through a waiting message, a
 * retry in the same run, a turn that waits for the connection, and Retry of a turn Hermes is not known to have; what
 * the outbox holds is asked of it when a chat comes on screen, and leaves it when the message is taken back.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TypedChatSubmissionTest {

    /**
     * The port as the screen sees it: every message is sent under an id, and the outbox is the test's, keyed by the
     * chat a message was kept for ([chat], which an open moves).
     */
    private class Port : TypedChatPort {
        val sent = mutableListOf<Pair<String, String>>()
        val kept = LinkedHashMap<String, WaitingMessage>()
        val chats = HashMap<String, String>()
        val dropped = mutableListOf<String>()
        val updates = MutableSharedFlow<TypedChatUpdate>(extraBufferCapacity = 16)
        val watching = MutableSharedFlow<TypedChatUpdate>(extraBufferCapacity = 16)
        val opens = HashMap<String, CompletableDeferred<ChatOpen>>()
        val keepMessages = mutableListOf<WaitingMessage>()
        val detached = mutableListOf<String>()

        /** What the outbox holds for the chat on screen, when the test says so (by whether that read waited for [heldGate]); else what was kept for it. */
        var heldAnswer: ((gated: Boolean) -> List<HeldMessage>)? = null

        /** When set, a read of the outbox waits for it first (a read the screen does not stand still for). */
        var heldGate: CompletableDeferred<Unit>? = null

        /** A launch's restore answers this. */
        var history: ChatOpen = ChatOpen.None

        /** The stored id of the chat on screen, as the real port knows it once the chat exists on the server. */
        var stored: String? = null

        /** Whether a send reaches the port: offline, no chat is started by a message. */
        var online = true

        /** Whether the wire the client has repeats a send under an id (a session authority); null before there is a client. */
        var repeats: Boolean? = true

        /** The chat the port is on: a new one until a stored one opens; the one an open is under way for meanwhile, as the real port keys what is kept. */
        var chat: String = "new:"
        private var opening: String? = null

        /** What a send answers; by default the port's [updates], as the screen drives them. */
        var answer: () -> Flow<TypedChatUpdate> = { updates }

        override fun send(text: String): Flow<TypedChatUpdate> = error("a message is sent under its id")

        override fun send(text: String, pictures: List<SentPicture>, id: String): Flow<TypedChatUpdate> {
            sent += text to id
            // as the real port: the chat exists on the server from the first message that reaches it, and the new chat's
            // entries are its; offline, nothing reaches it and no chat is started
            if (online) {
                stored = stored ?: "created-1"
                if (chat == "new:") {
                    chat = "created-1"
                    chats.keys.toList().forEach { key -> if (chats[key] == "new:") chats[key] = "created-1" }
                }
            }
            kept += id to WaitingMessage(text, id = id)
            chats += id to chat
            return answer()
        }

        override suspend fun keep(message: WaitingMessage) {
            keepMessages += message
            kept += message.id to message
            chats += message.id to (opening ?: chat)
        }

        override suspend fun drop(id: String) {
            dropped += id
            kept -= id
        }

        override suspend fun attach(name: String, mime: String, bytes: ByteArray) =
            AttachOutcome.Up(ref = if (name.endsWith(".pdf")) "[file:$name]" else null, path = "/home/user/karga/$name")

        override suspend fun detach(path: String): Boolean {
            detached += path
            return true
        }

        override suspend fun openChat(id: String): ChatOpen {
            opening = id
            return try {
                CompletableDeferred<ChatOpen>().also { opens += id to it }.await().also { if (it is ChatOpen.Opened) chat = id; stored = id }
            } finally {
                opening = null
            }
        }

        override suspend fun history(): ChatOpen = history.also { if (it is ChatOpen.Opened) chat = "stored-1"; stored = "stored-1" }

        override fun leaveChat() {
            // as the real port: a stored chat is left for the new one of the bot on screen; a new chat stays where it is
            if (!chat.startsWith("new:")) chat = "new:"
            stored = null
        }

        override fun storedChat(): String? = stored

        override fun repeatsUnderId(): Boolean? = repeats

        override suspend fun held(): List<HeldMessage> {
            val gate = heldGate
            heldGate = null
            gate?.await()
            return heldAnswer?.invoke(gate != null) ?: kept.values.filter { chats[it.id] == chat }.map { HeldMessage(it, sent = false) }
        }

        override fun watch(): Flow<TypedChatUpdate> = watching
    }

    /** The controller on the test's background: a turn's stream is collected for as long as the port keeps it open. */
    private fun TestScope.controller(port: Port) = TypedChatController(port, backgroundScope)

    @Test
    fun `a message has an identity from the tap, and the same one goes out`() = runTest {
        val port = Port()
        val controller = controller(port)
        controller.edit("Check backup")
        controller.send()
        runCurrent()
        val turn = controller.state.value.turns.single()
        assertEquals(Submission(turn.submission!!.id, admitted = false), turn.submission)
        assertEquals("Check backup" to turn.submission!!.id, port.sent.single())
        assertEquals("the message is the outbox's, before its frame goes out", turn.submission!!.id, port.kept.keys.single())
        runCurrent()
        port.updates.emit(TypedChatUpdate.Admitted(turn.submission!!.id))
        runCurrent()
        assertEquals(Submission(turn.submission!!.id, admitted = true), controller.state.value.turns.single().submission)
    }

    @Test
    fun `a waiting message keeps its identity when it goes, and loses its entry when it is taken back`() = runTest {
        val port = Port()
        val release = CompletableDeferred<Unit>()
        val busy = TypedChatController(port.apply { answer = { flow { release.await(); emit(TypedChatUpdate.Complete) } } }, backgroundScope)
        busy.edit("one")
        busy.send()
        runCurrent()
        // the next turn's stream stays open: its turn is looked at while it runs
        port.answer = { flow { awaitCancellation() } }
        busy.edit("two")
        busy.send()
        runCurrent()
        val taken = busy.state.value.waiting.single()
        assertTrue("kept with an identity of its own", taken.id.isNotEmpty())
        assertEquals(taken.id, port.kept.keys.last())

        // taken back (Edit): it is the composer's again, and its entry leaves
        busy.takeBack(0)
        runCurrent()
        assertEquals("two", busy.state.value.draft)
        assertEquals(listOf(taken.id), port.dropped)
        assertTrue(busy.state.value.waiting.isEmpty())

        // typed again, it is a new message with a new id, and goes under it
        busy.edit("two, again")
        busy.send()
        runCurrent()
        val again = busy.state.value.waiting.single()
        assertTrue(again.id.isNotEmpty() && again.id != taken.id)
        release.complete(Unit)
        runCurrent()
        assertEquals(again.id, busy.state.value.turns.last().submission?.id)
        assertEquals(listOf("one", "two, again"), busy.state.value.turns.map { it.prompt })
    }

    @Test
    fun `retry of a turn Hermes is not known to have goes under its own id, of one it has, under a new one`() = runTest {
        val port = Port()
        val controller = controller(port)
        controller.edit("first words")
        controller.send()
        runCurrent()
        val first = controller.state.value.turns.single().submission!!
        port.updates.emit(TypedChatUpdate.Admitted(first.id))
        // the stream ends without the turn: Hermes was heard to have the message, but the reply never came
        port.updates.emit(TypedChatUpdate.Failed("boom"))
        runCurrent()
        assertNull("a turn that ended is Hermes's: Retry makes it a new message", controller.state.value.turns.single().submission)
        controller.retry()
        runCurrent()
        assertEquals("first words", port.sent.last().first)
        assertNotEquals("a new message, a new id", first.id, port.sent.last().second)
        runCurrent()

        // a turn interrupted before Hermes said it has the message keeps its id, and Retry is safe under it
        var n = 0
        val lost = TypedChatController(TypedChatPort { flow { if (n++ == 0) throw IOException("socket gone") else { emit(TypedChatUpdate.Delta("ok")); awaitCancellation() } } }, backgroundScope)
        lost.edit("again")
        lost.send()
        runCurrent()
        val interrupted = lost.state.value.turns.single()
        assertEquals(TypedChatTurn.Status.Interrupted, interrupted.status)
        assertEquals(Submission(interrupted.submission!!.id, admitted = false), interrupted.submission)
        lost.retry()
        runCurrent()
        assertEquals("under the same id, in the state and so on the wire", interrupted.submission!!.id, lost.state.value.turns.last().submission!!.id)
        assertEquals(TypedChatTurn.Status.Sending, lost.state.value.turns.last().status)
    }

    @Test
    fun `a turn that waits for the connection is a message not sent, and stop keeps its id on the turn`() = runTest {
        val port = Port()
        val controller = controller(port)
        controller.edit("offline")
        controller.send()
        runCurrent()
        assertFalse(controller.state.value.unsent)
        port.updates.emit(TypedChatUpdate.Unsent)
        runCurrent()
        assertTrue(controller.state.value.unsent)
        assertTrue("nothing runs that Stop could stop: the turn is still the phone's message, not a reply", controller.state.value.busy)
        val id = controller.state.value.turns.single().submission!!.id

        controller.stop()
        runCurrent()
        val turn = controller.state.value.turns.single()
        assertEquals(TypedChatTurn.Status.Interrupted, turn.status)
        assertEquals("its id stays for Retry", id, turn.submission?.id)
        assertEquals("nothing goes out for it again on its own", listOf(id), port.dropped)
        assertFalse(controller.state.value.unsent)
    }

    @Test
    fun `a waiting message is dropped from the outbox with Stop, and keeps its id no longer`() = runTest {
        val port = Port()
        val controller = controller(port)
        controller.edit("one")
        controller.send()
        runCurrent()
        controller.edit("two")
        controller.send()
        runCurrent()
        val unsent = controller.state.value.turns.single().submission!!.id
        val waiting = controller.state.value.waiting.single().id
        controller.stop()
        runCurrent()
        assertEquals("two", controller.state.value.draft)
        assertEquals("both entries leave: the turn is no longer wanted, and what waited is back in the composer", setOf(unsent, waiting), port.dropped.toSet())
    }

    @Test
    fun `Edit on the first of two waiting messages takes that one alone`() = runTest {
        val port = Port()
        val controller = TypedChatController(port.apply { answer = { flow { awaitCancellation() } } }, backgroundScope)
        controller.edit("one")
        controller.send()
        runCurrent()
        controller.edit("two")
        controller.send()
        runCurrent()
        controller.edit("three")
        controller.send()
        runCurrent()
        val ids = controller.state.value.waiting.map { it.id }
        val one = controller.state.value.turns.single().submission!!.id
        assertEquals(listOf("two", "three"), controller.state.value.waiting.map { it.text })

        controller.takeBack(0)
        runCurrent()
        assertEquals("two", controller.state.value.draft)
        assertEquals("the one after it stays on the line", listOf("three"), controller.state.value.waiting.map { it.text })
        assertEquals("and exactly that one leaves the outbox", listOf(ids[0]), port.dropped)
        assertEquals("the running turn's and the one after it stay", setOf(one, ids[1]), port.kept.keys.toSet())
    }

    @Test
    fun `a message sent while a stored chat loads is kept at once for that chat, and is not doubled when it opens`() = runTest {
        val port = Port()
        val controller = controller(port)
        assertTrue(controller.openChat("stored-1"))
        runCurrent()
        controller.edit("typed while it loads")
        controller.send()
        runCurrent()
        val id = controller.state.value.waiting.single().id
        assertEquals("kept at once, under the chat being opened: the app may stop before it opens", listOf(id), port.kept.keys.toList())
        assertEquals("stored-1", port.chats[id])
        assertEquals("nothing is sent", 0, port.sent.size)

        port.opens.getValue("stored-1").complete(ChatOpen.Opened(emptyList()))
        runCurrent()
        assertEquals("it goes as the chat's, once", listOf("typed while it loads"), controller.state.value.turns.map { it.prompt })
        assertEquals("not doubled from the outbox", emptyList<WaitingMessage>(), controller.state.value.waiting)
        assertEquals(listOf("typed while it loads" to id), port.sent)
    }

    @Test
    fun `a message sent while a stored chat loads leaves the outbox when the chat cannot be opened`() = runTest {
        val port = Port()
        val controller = controller(port)
        controller.openChat("stored-1")
        runCurrent()
        controller.edit("typed while it loads")
        controller.send()
        runCurrent()
        val id = controller.state.value.waiting.single().id
        port.opens.getValue("stored-1").complete(ChatOpen.Failed("not_found"))
        runCurrent()
        assertEquals("back in the composer, as before", "typed while it loads", controller.state.value.draft)
        assertEquals(emptyList<WaitingMessage>(), controller.state.value.waiting)
        assertEquals("and its entry leaves: nothing goes out for it on its own", listOf(id), port.dropped)
    }

    @Test
    fun `what the outbox holds comes back oldest first, the ones that left before the ones that never did`() = runTest {
        val port = Port()
        port.kept += mapOf(
            "s1" to WaitingMessage("first out", id = "s1", wire = "first out"),
            "w1" to WaitingMessage("never left", id = "w1"),
            "s2" to WaitingMessage("second out", id = "s2", wire = "second out"),
        )
        port.chats += mapOf("s1" to "new:", "w1" to "new:", "s2" to "new:")
        port.heldAnswer = { listOf("s1", "s2").map { HeldMessage(port.kept.getValue(it), sent = true) } + listOf(HeldMessage(port.kept.getValue("w1"), sent = false)) }
        val controller = controller(port)
        controller.switchBot(null, "")
        runCurrent()
        assertEquals("the first that left goes again at once, under its id", "first out" to "s1", port.sent.single())
        assertEquals(listOf("first out"), controller.state.value.turns.map { it.prompt })
        assertEquals("the rest that left come before the ones that never did", listOf("second out", "never left"), controller.state.value.waiting.map { it.text })
    }

    @Test
    fun `a turn Hermes is not known to have is not ended by the server's silence, and one it has is`() = runTest {
        val port = Port()
        val controller = controller(port)
        controller.edit("maybe lost")
        controller.send()
        runCurrent()
        val id = controller.state.value.turns.single().submission!!.id
        // a reconnect: the server says nothing runs, and its rows do not hold the prompt
        controller.resync(ChatResync(turns = emptyList(), running = false, askedAt = System.nanoTime()))
        runCurrent()
        assertEquals("the port is still sending it under its id: the turn stays", TypedChatTurn.Status.Sending, controller.state.value.turns.single().status)

        port.updates.emit(TypedChatUpdate.Admitted(id))
        runCurrent()
        controller.resync(ChatResync(turns = emptyList(), running = false, askedAt = System.nanoTime()))
        runCurrent()
        val turn = controller.state.value.turns.single()
        assertEquals("Hermes had it and lost the turn: it ends, with its text for Retry, and never says Thinking for good", TypedChatTurn.Status.Interrupted, turn.status)
        assertEquals(listOf(id), port.dropped)
        controller.retry()
        runCurrent()
        assertNotEquals("Retry is a new message: nothing is sent again under an id Hermes has", id, port.sent.last().second)
    }

    @Test
    fun `another chat opens over a message that waits for the connection, and the message stays its chat's`() = runTest {
        val port = Port()
        port.online = false
        val controller = controller(port)
        controller.edit("offline")
        controller.send()
        runCurrent()
        port.updates.emit(TypedChatUpdate.Unsent)
        runCurrent()
        val id = controller.state.value.turns.single().submission!!.id
        assertTrue("nothing runs: the chat opens", controller.openChat("stored-1"))
        runCurrent()
        assertEquals(emptyList<TypedChatTurn>(), controller.state.value.turns)
        assertFalse(controller.state.value.unsent)
        assertEquals("its entry stays with its chat", listOf(id), port.kept.keys.toList())
        port.opens.getValue("stored-1").complete(ChatOpen.Opened(emptyList()))
        runCurrent()
        assertEquals("and nothing of it is sent in the other chat", 1, port.sent.size)
        port.chat = "new:"
        controller.switchBot(null, "")
        runCurrent()
        assertEquals("back in its own chat, it goes again under its id", listOf(id), port.sent.map { it.second }.distinct())
        assertEquals(Submission(id, admitted = false), controller.state.value.turns.single().submission)
    }

    @Test
    fun `a start of the phone's own turn with no turn of its own on screen shows that turn`() = runTest {
        // the row that ran with the message's prompt was another device's: the message is queued behind it, and its turn
        // starts after that one ended, when nothing of the phone's own is on screen
        val port = Port()
        port.heldAnswer = { listOf(HeldMessage(WaitingMessage("yes", id = "s1", wire = "yes"), sent = true)) }
        val controller = controller(port)
        assertTrue(controller.openChat("stored-1"))
        runCurrent()
        port.opens.getValue("stored-1").complete(ChatOpen.Opened(listOf(TypedChatTurn(prompt = "yes", reply = "Wor", status = TypedChatTurn.Status.Sending, turnId = "joined"))))
        runCurrent()
        assertEquals("one bubble: the row is the message's turn from here", listOf("yes"), controller.state.value.turns.map { it.prompt })
        assertEquals(Submission("s1", admitted = false), controller.state.value.turns.single().submission)
        port.updates.emit(TypedChatUpdate.Admitted("s1"))
        port.watching.emit(TypedChatUpdate.Complete)
        runCurrent()
        assertEquals(TypedChatTurn.Status.Complete, controller.state.value.turns.single().status)

        port.updates.emit(TypedChatUpdate.TurnStarted("t-9", "yes", "so far", own = true))
        runCurrent()
        assertEquals("the queued message's turn is a bubble of its own, and the reply streams onto it", listOf("yes", "yes"), controller.state.value.turns.map { it.prompt })
        val turn = controller.state.value.turns.last()
        assertEquals("t-9", turn.turnId)
        assertEquals("so far", turn.reply)
        assertEquals(TypedChatTurn.Status.Sending, turn.status)
    }

    @Test
    fun `the rows never end a message Hermes is not known to have, whatever their text`() = runTest {
        val port = Port()
        val controller = controller(port)
        controller.edit("yes")
        controller.send()
        runCurrent()
        val first = controller.state.value.turns.single().submission!!.id
        port.updates.emit(TypedChatUpdate.Admitted(first))
        port.updates.emit(TypedChatUpdate.Complete)
        runCurrent()
        // "yes" again, and the connection lost before its answer
        controller.edit("yes")
        controller.send()
        runCurrent()
        val second = controller.state.value.turns.last().submission!!.id
        val answered = TypedChatTurn(prompt = "yes", reply = "Sure", status = TypedChatTurn.Status.Complete)

        // the reconnect's rows end with the first "yes"
        controller.resync(ChatResync(turns = listOf(answered), running = false, askedAt = System.nanoTime()))
        runCurrent()
        assertEquals("the second is the port's to send again: its text is no word on it", listOf("yes", "yes"), controller.state.value.turns.map { it.prompt })
        assertEquals(TypedChatTurn.Status.Sending, controller.state.value.turns.last().status)
        assertEquals(Submission(second, admitted = false), controller.state.value.turns.last().submission)

        // Hermes' word on the repeat is: it had it, and the turn ran and ended; the rows are the truth then
        port.updates.emit(TypedChatUpdate.Admitted(second))
        runCurrent()
        controller.resync(ChatResync(turns = listOf(answered, answered), running = false, askedAt = System.nanoTime()))
        runCurrent()
        assertEquals("one turn of each message", listOf("yes", "yes"), controller.state.value.turns.map { it.prompt })
        assertEquals(TypedChatTurn.Status.Complete, controller.state.value.turns.last().status)
        assertEquals("Sure", controller.state.value.turns.last().reply)
    }

    @Test
    fun `New chat over the chat a launch restores, or over one this phone started, opens a new chat when a message waits`() = runTest {
        val port = Port()
        val controller = controller(port)
        port.history = ChatOpen.Opened(listOf(TypedChatTurn(prompt = "earlier", reply = "answer", status = TypedChatTurn.Status.Complete)))
        controller.loadHistory()
        runCurrent()
        controller.edit("one")
        controller.send()
        runCurrent()
        port.updates.emit(TypedChatUpdate.Unsent)
        runCurrent()
        controller.edit("two")
        controller.send()
        runCurrent()
        val one = controller.state.value.turns.single { it.prompt == "one" }.submission!!.id
        val two = controller.state.value.waiting.single().id
        assertTrue(controller.state.value.unsent)
        port.stored = "stored-1"

        // the chat on screen exists on the server: New chat opens a new one over it, and the messages stay its own
        controller.newChat()
        runCurrent()
        assertEquals(emptyList<TypedChatTurn>(), controller.state.value.turns)
        assertEquals(emptyList<WaitingMessage>(), controller.state.value.waiting)
        assertEquals("nothing leaves the outbox", emptyList<String>(), port.dropped)
        assertTrue(controller.openChat("stored-1"))
        runCurrent()
        port.opens.getValue("stored-1").complete(ChatOpen.Opened(emptyList()))
        runCurrent()
        assertEquals("back in it, both come back, the first sent again under its id", listOf("one" to one, "one" to one), port.sent)
        assertEquals(listOf("one"), controller.state.value.turns.map { it.prompt })
        assertEquals(listOf("two"), controller.state.value.waiting.map { it.text })

        // a chat this phone started: the same
        controller.newChat()
        runCurrent()
        controller.edit("three")
        controller.send()
        runCurrent()
        val three = controller.state.value.turns.single().submission!!.id
        controller.edit("four")
        controller.send()
        runCurrent()
        controller.newChat()
        runCurrent()
        assertEquals("the chat exists (its first message reached the port): a new chat opens", emptyList<TypedChatTurn>(), controller.state.value.turns)
        assertTrue(controller.openChat("created-1"))
        runCurrent()
        port.opens.getValue("created-1").complete(ChatOpen.Opened(emptyList()))
        runCurrent()
        assertEquals(listOf("three"), controller.state.value.turns.map { it.prompt })
        assertEquals(listOf("four"), controller.state.value.waiting.map { it.text })
        assertEquals(three, controller.state.value.turns.single().submission?.id)
    }

    @Test
    fun `a chat that does not open over a message not sent yet leaves that message sent again under its id`() = runTest {
        val port = Port()
        val controller = controller(port)
        controller.edit("one")
        controller.send()
        runCurrent()
        port.updates.emit(TypedChatUpdate.Unsent)
        runCurrent()
        controller.edit("two")
        controller.send()
        runCurrent()
        val one = controller.state.value.turns.single().submission!!.id
        assertTrue(controller.openChat("gone-9"))
        runCurrent()
        port.opens.getValue("gone-9").complete(ChatOpen.Failed("not_found"))
        runCurrent()
        assertTrue(controller.state.value.openFailed)
        assertEquals(listOf("one"), controller.state.value.turns.map { it.prompt })
        assertEquals("sent again under its id, not left saying it is not sent for good", listOf("one" to one, "one" to one), port.sent)
        assertEquals(Submission(one, admitted = false), controller.state.value.turns.single().submission)
        assertEquals("its waiting one follows it", listOf("two"), controller.state.value.waiting.map { it.text })
        assertEquals(emptyList<String>(), port.dropped)
    }

    @Test
    fun `a message that left and waits behind another goes again with the text that went out the first time`() = runTest {
        val port = Port()
        port.heldAnswer = {
            listOf(
                HeldMessage(WaitingMessage("first out", id = "s1", wire = "first out"), sent = true),
                HeldMessage(WaitingMessage("the logs", id = "s2", wire = "the logs @file:attachments/1"), sent = true),
            )
        }
        val controller = controller(port)
        controller.switchBot(null, "")
        runCurrent()
        assertEquals("first out" to "s1", port.sent.single())
        assertTrue("a turn the outbox brings back is made here, and marked so", controller.state.value.turns.single().madeHere)
        port.updates.emit(TypedChatUpdate.Complete)
        runCurrent()
        assertEquals("the second goes under its id, with its text", "the logs @file:attachments/1" to "s2", port.sent.last())
        val kept = port.keepMessages.last { it.id == "s2" }
        assertEquals("and is kept as what left the phone, with the text that went out", "the logs @file:attachments/1", kept.wire)
        assertEquals(OutboundMessage.State.Sent, kept.toOutbound("new:").state)
    }

    @Test
    fun `retry of a message that left and is not known to have reached Hermes goes under its id with the text that went out`() = runTest {
        val port = Port()
        port.heldAnswer = { listOf(HeldMessage(WaitingMessage("the logs", id = "s1", wire = "the logs @file:attachments/1"), sent = true)) }
        var tries = 0
        val controller = TypedChatController(port.apply { answer = { flow { if (tries++ == 0) throw IOException("socket gone") else awaitCancellation() } } }, backgroundScope)
        controller.switchBot(null, "")
        runCurrent()
        assertEquals(TypedChatTurn.Status.Interrupted, controller.state.value.turns.single().status)
        controller.retry()
        runCurrent()
        assertEquals("under the same id", "s1", port.sent.last().second)
        assertEquals("with the text that went out the first time, which Hermes knows under that id", "the logs @file:attachments/1", port.sent.last().first)
    }

    @Test
    fun `on the older wire Edit on a message not sent yet gives its text back before what is typed, its attachments, and lets the rest go`() = runTest {
        // BL-12: on the wire of ids a picture that is up is not taken off the server, and goes with nothing; the
        // controller's own tests say so. Here the server would hand it to the next prompt, so it comes off
        val port = Port()
        port.repeats = false
        val controller = TypedChatController(port, backgroundScope, previewDispatcher = Dispatchers.Unconfined)
        controller.addAttachment("report.pdf", "12 KB", KargaAttachKind.File, "application/pdf", ByteArray(1))
        runCurrent()
        controller.addAttachment("shot.png", "1 KB", KargaAttachKind.Image, "image/png", ByteArray(1))
        runCurrent()
        controller.edit("one")
        controller.send()
        runCurrent()
        port.updates.emit(TypedChatUpdate.Unsent)
        runCurrent()
        controller.edit("two")
        controller.send()
        runCurrent()
        controller.edit("typed meanwhile")
        val one = controller.state.value.turns.single().submission!!.id

        controller.takeBackUnsent()
        runCurrent()
        assertEquals("its text before what is typed now", "one\n\ntyped meanwhile", controller.state.value.draft)
        val staged = controller.state.value.staged
        assertEquals(listOf("report.pdf", "shot.png"), staged.map { it.attachment.name })
        val file = staged[0].attachment
        assertEquals("the file is still the server's, by its reference", KargaAttachState.Ready, file.state)
        assertEquals("[file:report.pdf]", staged[0].ref)
        assertEquals("the picture's bytes are gone: it says to attach it again", KargaAttachState.Failed(KargaChatCopy.ATTACH_AGAIN), staged[1].attachment.state)
        assertEquals("and it comes off the server, and out of the port's staged pictures, so it does not go with the next message", listOf("/home/user/karga/shot.png"), port.detached)
        assertEquals("the messages that waited behind it go, as when a turn ends", listOf("two"), controller.state.value.turns.map { it.prompt })
        assertEquals("its entry leaves", listOf(one), port.dropped)
        assertEquals("and nothing of the taken-back one goes with them", listOf("one [file:report.pdf]", "two"), port.sent.map { it.first })
    }

    @Test
    fun `a message sent while the outbox is read is not doubled, and a chat left meanwhile gets nothing of it`() = runTest {
        val port = Port()
        val controller = controller(port)
        port.heldAnswer = { listOf(HeldMessage(WaitingMessage("kept while away", id = "k-1"), sent = false)) }
        val read = CompletableDeferred<Unit>()
        port.heldGate = read
        controller.switchBot(null, "")
        runCurrent()
        // a message typed and sent meanwhile: it is the screen's, and the outbox's
        controller.edit("meanwhile")
        controller.send()
        runCurrent()
        read.complete(Unit)
        runCurrent()
        assertEquals("what was sent meanwhile went at once, as nothing ran", listOf("meanwhile"), controller.state.value.turns.map { it.prompt })
        assertEquals("what was kept waits behind it, once: not a second time from the outbox", listOf("kept while away"), controller.state.value.waiting.map { it.text })
        assertEquals(listOf("meanwhile"), port.sent.map { it.first })

        // another chat opened while the outbox was read: nothing of it is written into that one
        port.sent.clear()
        port.heldAnswer = { gated -> if (gated) listOf(HeldMessage(WaitingMessage("kept for the other chat", id = "k-2"), sent = false)) else emptyList() }
        val other = CompletableDeferred<Unit>()
        port.heldGate = other
        controller.switchBot(null, "")
        runCurrent()
        controller.newChat()
        runCurrent()
        other.complete(Unit)
        runCurrent()
        assertEquals(emptyList<TypedChatTurn>(), controller.state.value.turns)
        assertEquals(emptyList<WaitingMessage>(), controller.state.value.waiting)
        assertEquals("and nothing is sent", emptyList<String>(), port.sent.map { it.first })
    }

    @Test
    fun `a waiting message that leaves the line before its entry is kept ends nothing`() = runTest {
        val port = Port()
        val controller = controller(port)
        controller.edit("one")
        controller.send()
        runCurrent()
        val one = controller.state.value.turns.single().submission!!.id
        controller.edit("two")
        controller.send()
        val two = controller.state.value.waiting.single().id
        // Stop before the scope runs: the waiting message is back in the composer, and the turn is no longer wanted
        controller.stop()
        runCurrent()
        assertEquals("two", controller.state.value.draft)
        assertEquals(setOf(one, two), port.dropped.toSet())
        assertTrue("nothing is kept for either", port.kept.isEmpty())
    }

    @Test
    fun `Edit on a message not sent yet with nothing typed gives its text back alone`() = runTest {
        val port = Port()
        val controller = controller(port)
        controller.edit("one")
        controller.send()
        runCurrent()
        port.updates.emit(TypedChatUpdate.Unsent)
        runCurrent()
        controller.takeBackUnsent()
        runCurrent()
        assertEquals("its text, and no word of an empty composer", "one", controller.state.value.draft)
    }

    @Test
    fun `retry of a message with a file that was stopped before its answer goes under its id with the file's reference`() = runTest {
        val port = Port()
        val controller = TypedChatController(port, backgroundScope, previewDispatcher = Dispatchers.Unconfined)
        controller.addAttachment("report.pdf", "12 KB", KargaAttachKind.File, "application/pdf", ByteArray(1))
        runCurrent()
        controller.edit("one")
        controller.send()
        runCurrent()
        val one = controller.state.value.turns.single().submission!!.id
        assertEquals("one [file:report.pdf]", port.sent.single().first)
        controller.stop()
        runCurrent()
        assertEquals(TypedChatTurn.Status.Interrupted, controller.state.value.turns.single().status)

        controller.retry()
        runCurrent()
        assertEquals("under the same id, with the text that went out the first time", "one [file:report.pdf]" to one, port.sent.last())
        assertEquals("and kept as what left the phone, with that text", "one [file:report.pdf]", port.keepMessages.last { it.id == one }.wire)
    }

    @Test
    fun `retry of a message Hermes is known to have is a new message, kept as one that never left`() = runTest {
        val port = Port()
        val controller = controller(port)
        controller.edit("one")
        controller.send()
        runCurrent()
        val one = controller.state.value.turns.single().submission!!.id
        port.updates.emit(TypedChatUpdate.Admitted(one))
        runCurrent()
        controller.stop()
        runCurrent()
        controller.retry()
        runCurrent()
        val again = port.sent.last().second
        assertNotEquals("a new id", one, again)
        assertEquals("its entry is kept as never left: no text is held as gone out under it", null, port.keepMessages.last { it.id == again }.wire)
    }

    @Test
    fun `on the older wire Retry keeps no id, and is a new message`() = runTest {
        val port = Port()
        port.repeats = false
        val controller = controller(port)
        controller.edit("one")
        controller.send()
        runCurrent()
        val one = controller.state.value.turns.single().submission!!.id
        controller.stop()
        runCurrent()
        controller.retry()
        runCurrent()
        assertEquals("one", port.sent.last().first)
        assertNotEquals("a new message: a new id", one, controller.state.value.turns.last().submission?.id)
        assertEquals("with no text held as gone out under it", null, port.keepMessages.last { it.text == "one" }.wire)
    }

    @Test
    fun `a message that left, brought back while a send of this phone's runs, waits on the line and goes when that turn ends`() = runTest {
        val port = Port()
        port.heldAnswer = { gated -> if (gated) listOf(HeldMessage(WaitingMessage("left before", id = "k-1", wire = "left before"), sent = true)) else emptyList() }
        val controller = controller(port)
        val read = CompletableDeferred<Unit>()
        port.heldGate = read
        controller.switchBot(null, "")
        runCurrent()
        // a message typed and sent meanwhile: it goes at once, as nothing ran
        controller.edit("meanwhile")
        controller.send()
        runCurrent()
        read.complete(Unit)
        runCurrent()
        assertEquals("its send is not cancelled", listOf("meanwhile"), controller.state.value.turns.map { it.prompt })
        assertEquals(TypedChatTurn.Status.Sending, controller.state.value.turns.single().status)
        assertEquals("the one that left before waits on the line, first", listOf("left before"), controller.state.value.waiting.map { it.text })
        assertEquals(listOf("meanwhile"), port.sent.map { it.first })

        // the meanwhile turn ends: the one that left before goes again under its id, with its text
        port.updates.emit(TypedChatUpdate.Complete)
        runCurrent()
        assertEquals(listOf("meanwhile", "left before"), controller.state.value.turns.map { it.prompt })
        assertEquals("left before" to "k-1", port.sent.last())
    }

    @Test
    fun `a new chat with messages not sent, asked for a new chat, is that same chat`() = runTest {
        val port = Port()
        port.online = false
        val controller = controller(port)
        controller.edit("one")
        controller.send()
        runCurrent()
        port.updates.emit(TypedChatUpdate.Unsent)
        controller.edit("two")
        controller.send()
        runCurrent()
        val unsent = controller.state.value.turns.single().submission!!.id
        val waiting = controller.state.value.waiting.single().id
        assertEquals(setOf(unsent, waiting), port.kept.keys)

        controller.newChat()
        runCurrent()
        assertEquals("nothing leaves the outbox: no chat can open that one again, so its messages stay", emptyList<String>(), port.dropped)
        assertEquals("and it is the same chat on screen", listOf("one"), controller.state.value.turns.map { it.prompt })
        assertEquals(listOf("two"), controller.state.value.waiting.map { it.text })
        assertTrue(controller.state.value.unsent)
    }

    @Test
    fun `a bot switch leaves a new chat's messages not sent in the outbox, and they come back in that bot's next new chat`() = runTest {
        val port = Port()
        port.online = false
        val controller = controller(port)
        controller.edit("one")
        controller.send()
        runCurrent()
        port.updates.emit(TypedChatUpdate.Unsent)
        controller.edit("two")
        controller.send()
        runCurrent()
        val unsent = controller.state.value.turns.single().submission!!.id
        val waiting = controller.state.value.waiting.single().id

        controller.switchBot(null, "")
        runCurrent()
        assertEquals("nothing leaves the outbox", emptyList<String>(), port.dropped)
        assertEquals(setOf(unsent, waiting), port.kept.keys)
        // the other bot's new chat has nothing of it; back in this bot's new chat, both come back, the first sent again
        // under its id
        port.chat = "new:other"
        controller.switchBot(null, "")
        runCurrent()
        assertTrue(controller.state.value.turns.isEmpty())
        assertEquals(emptyList<WaitingMessage>(), controller.state.value.waiting)
        port.chat = "new:"
        controller.switchBot(null, "")
        runCurrent()
        assertEquals(listOf("one"), controller.state.value.turns.map { it.prompt })
        assertEquals(unsent, controller.state.value.turns.single().submission?.id)
        assertEquals(listOf("two"), controller.state.value.waiting.map { it.text })
    }
}
