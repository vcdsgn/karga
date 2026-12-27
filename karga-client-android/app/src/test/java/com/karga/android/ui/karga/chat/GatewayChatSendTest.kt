package com.karga.android.ui.karga.chat

import android.app.Application
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.GatewayClient
import com.karga.android.net.InMemoryMessageOutbox
import com.karga.android.net.InMemorySessionStore
import com.karga.android.net.InMemoryWatermarks
import com.karga.android.net.MessageOutbox
import com.karga.android.net.OutboundMessage
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.SessionStore
import com.karga.android.net.TestFrames
import com.karga.android.net.TransportStatus
import com.karga.android.ui.chat.ChatDeleteResult
import com.karga.android.ui.chat.Submission
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import com.karga.android.ui.chat.TurnApprovalAnswer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Answers the newest frame of [method] on this socket, as the server would, once. */
private fun ScriptedTransport.answerLatest(method: String, result: String) {
    val request = sent.last { it.contains("\"$method\"") }
    frame(TestFrames.respondTo(request, result))
}

/** Answers the newest frame of [method] on this socket with a refusal, as Hermes does; [data] is the error's data. */
private fun ScriptedTransport.refuseLatest(method: String, code: Int, message: String, data: String? = null) {
    val request = sent.last { it.contains("\"$method\"") }
    val id = Json.parseToJsonElement(request).jsonObject.getValue("id").jsonPrimitive.content
    val error = kotlinx.serialization.json.buildJsonObject {
        put("code", code)
        put("message", message)
        data?.let { put("data", Json.parseToJsonElement(it)) }
    }
    frame("""{"jsonrpc":"2.0","id":$id,"error":$error}""")
}

/**
 * BL-11: a message is sent once, whatever the connection does, through the real port and client over a scripted socket.
 * Hermes 1.0 (behind a karga-core that passes ids) answers a `prompt.submit` under the phone's own `submission_id`
 * with the same admission however many times it comes; so a submit that could not go out, or whose answer was lost,
 * goes again under the same id once the connection is up, and the turn never ends as interrupted with the bot maybe
 * holding the message. On the older wire nothing of it changes. The outbox is the test's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GatewayChatSendTest {

    /** An outbox whose [remove] waits for [gate] when it is set: an entry's leaving takes as long as the test wants. */
    private class GatedOutbox(private val inner: MessageOutbox = InMemoryMessageOutbox()) : MessageOutbox by inner {
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun remove(id: String) {
            gate?.await()
            inner.remove(id)
        }
    }

    /** The chat port over a scripted socket, as Hermes 1.0 answers when [sessionAuthority] is set. */
    private class Harness(val scope: TestScope, val outbox: MessageOutbox = InMemoryMessageOutbox(), rpcTimeoutMs: Long = 60_000L) {
        val transport = ScriptedTransport()
        val client = GatewayClient(
            transport = transport,
            watermarks = InMemoryWatermarks(),
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0, rpcTimeoutMs = rpcTimeoutMs),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
        )
        val clients = kotlinx.coroutines.flow.MutableStateFlow<GatewayClient?>(client)
        val sessions = InMemorySessionStore()
        var sessionAuthority = true

        /** The bot's name as the port hears it: the gateway's profile before the roster, the bot's own after it. */
        var profile = "default"

        private fun ready() =
            TestFrames.gatewayReady("e2").let { if (sessionAuthority) it.replace("\"heartbeat\": true", "\"heartbeat\": true, \"session_authority\": true") else it }

        val port = GatewayChatPort(clients, sessions, scope = scope.backgroundScope, outbox = outbox, server = { "192.0.2.10" }, profile = { profile })

        fun start() {
            client.start()
            scope.runCurrent()
            transport.frame(ready())
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            scope.runCurrent()
            assertTrue("the socket is up", client.status.value is TransportStatus.Online)
        }

        /** The socket drops with a code the client retries, and nothing is answered until the test lets it. */
        fun drop() {
            transport.close(1001, "idle timeout")
            scope.runCurrent()
            assertTrue("waiting to retry", client.status.value is TransportStatus.WaitingToRetry)
        }

        /** The backoff runs out, the socket is up again, and the chat, when there is one, is re-attached with [rows] as the server holds it. */
        fun back(scope: TestScope, rows: String? = null) = with(scope) {
            advanceTimeBy(500)
            runCurrent()
            transport.frame(ready())
            runCurrent()
            transport.answerLatest("client.capabilities", """{"server_requests":[]}""")
            runCurrent()
            assertTrue(client.status.value is TransportStatus.Online)
            // the re-attach asks about the chat
            rows?.let { transport.answerLatest("session.resume", it) }
            runCurrent()
        }

        fun frames(method: String): List<JsonObject> =
            transport.sent.filter { it.contains("\"$method\"") }.map { Json.parseToJsonElement(it).jsonObject }

        fun answerRequest(id: Int, result: String) {
            val wire = transport.sent.first { Regex("\"id\":$id[,}]").containsMatchIn(it) }
            transport.frame(TestFrames.respondTo(wire, result))
        }

        fun params(method: String): JsonObject = frames(method).last().getValue("params").jsonObject

        fun entries() = kotlinx.coroutines.runBlocking { outbox.all() }
    }

    private fun wired(authority: Boolean = true, rpcTimeoutMs: Long = 60_000L, outbox: MessageOutbox = InMemoryMessageOutbox(), body: suspend TestScope.(Harness) -> Unit) = runTest {
        val h = Harness(this, outbox = outbox, rpcTimeoutMs = rpcTimeoutMs)
        h.sessionAuthority = authority
        h.start()
        try {
            body(h)
        } finally {
            h.client.stop()
            runCurrent()
        }
    }

    /** Lets a frame run its course: the socket's reader, the port, the collector (each a pass on the scheduler). */
    private fun TestScope.settle() = repeat(4) { runCurrent() }

    /** `session.resume`'s answer at a join, in Hermes' shape: the rows, nothing running. */
    private fun resumed(vararg rows: Pair<String, String>): String = resumeAnswer(running = false, null, "", *rows)

    /** The same with the turn that runs, and its text so far. */
    private fun resumedRunning(inflightUser: String?, inflightAssistant: String, vararg rows: Pair<String, String>): String =
        resumeAnswer(running = true, inflightUser, inflightAssistant, *rows)

    /** The new chat a message starts, as the server names it. */
    private val freshCreated = """{"session_id":"rt-9","stored_session_id":"stored-9","message_count":0,"messages":[],"info":{}}"""

    /** Its rows, in Hermes' shape, as a question about it is answered. */
    private fun freshRows(running: Boolean, inflightUser: String?, inflightAssistant: String, vararg rows: Pair<String, String>): String =
        resumeAnswer(running, inflightUser, inflightAssistant, *rows).replace("rt-1", "rt-9").replace("stored-1", "stored-9")

    private fun resumeAnswer(running: Boolean, inflightUser: String?, inflightAssistant: String, vararg rows: Pair<String, String>): String {
        val messages = rows.joinToString(",") { (role, text) -> """{"role":"$role","text":"$text"}""" }
        val inflight = if (running) ""","inflight":{"user":${if (inflightUser == null) "null" else "\"$inflightUser\""},"assistant":"$inflightAssistant","streaming":true}""" else ""
        return """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":${rows.size},"messages":[$messages],"running":$running,"info":{}$inflight}"""
    }

    private fun start(session: String, seq: Long, turn: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"$session","seq":$seq,"payload":{"turn_id":"$turn"}}}"""

    private fun delta(session: String, seq: Long, text: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"$session","seq":$seq,""" +
            """"payload":{"text":"$text"}}}"""

    private fun complete(session: String, seq: Long) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"$session","seq":$seq,"payload":{"text":"done","status":"complete"}}}"""

    /** The stored chat opened as a launch opens it: resumed for its rows and followed, one turn in the transcript. */
    private suspend fun TestScope.openChat(h: Harness, rows: String = resumed("user" to "Hi", "assistant" to "Hello")): TypedChatController {
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        h.answerRequest(2, rows)
        h.answerRequest(3, rows)
        settle()
        return controller
    }

    /** An approval Hermes asks for, in the captured shape (contract fixture), on the open chat's session. */
    private fun approvalAsked(srq: String, approvalId: String) =
        "{\"jsonrpc\":\"2.0\",\"id\":\"$srq\",\"method\":\"approval\",\"params\":{" +
            "\"session_id\":\"rt-1\",\"request_id\":\"$approvalId\",\"command\":\"rm -rf build\"," +
            "\"description\":\"Deletes the build folder\",\"choices\":[\"once\",\"session\",\"always\",\"deny\"]," +
            "\"tool_name\":\"bash\",\"allow_session\":true,\"allow_permanent\":false}}"

    /** The message leaves the phone; its frame is the newest `prompt.submit`. */
    private fun TestScope.sent(h: Harness, controller: TypedChatController, text: String = "Hello again"): JsonObject {
        controller.edit(text)
        controller.send()
        runCurrent()
        return h.frames("prompt.submit").last().getValue("params").jsonObject
    }

    @Test
    fun `a message goes out under its id, and the screen is told Hermes has it`() = wired { h ->
        val controller = openChat(h)
        val params = sent(h, controller)
        val turn = controller.state.value.turns.last()
        assertTrue("an identity of its own", turn.submission?.id?.isNotEmpty() == true)
        assertEquals(turn.submission?.id, params.getValue("submission_id").jsonPrimitive.content)
        assertEquals("rt-1", params.getValue("session_id").jsonPrimitive.content)
        assertFalse("not parked: a frame under an id is sent again by the port, never queued by the client", params.containsKey("queued"))
        // the entry is the outbox's, and says the frame went out while no answer is known
        val entry = h.entries().single()
        assertEquals(turn.submission?.id, entry.id)
        assertEquals(OutboundMessage.State.Sent, entry.state)
        assertEquals("stored-1", entry.chat)
        assertEquals("Hello again", entry.shown)
        assertEquals("Hello again", entry.wire)

        h.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started","user_row_id":5}""")
        settle()
        assertEquals(Submission(turn.submission!!.id, admitted = true), controller.state.value.turns.last().submission)
        assertTrue("Hermes has it: nothing is owed", h.entries().isEmpty())

        h.transport.frame(start("rt-1", 20, "t20"))
        h.transport.frame(delta("rt-1", 21, "Hi there"))
        h.transport.frame(complete("rt-1", 22))
        settle()
        assertEquals("Hi there", controller.state.value.turns.last().reply)
        assertNull("a turn that ended is Hermes's: nothing is kept for Retry", controller.state.value.turns.last().submission)
    }

    @Test
    fun `on the older wire the frame carries no id, and a send is as it was`() = wired(authority = false) { h ->
        val controller = openChat(h)
        val params = sent(h, controller)
        assertFalse("the older contract refuses a key it does not know", params.containsKey("submission_id"))
        val turn = controller.state.value.turns.last()
        assertEquals("the turn has its identity all the same", Submission(turn.submission!!.id, admitted = false), turn.submission)

        h.transport.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        settle()
        h.transport.frame(start("rt-1", 20, "t20"))
        h.transport.frame(delta("rt-1", 21, "Hi there"))
        h.transport.frame(complete("rt-1", 22))
        settle()
        assertEquals("Hi there", controller.state.value.turns.last().reply)
        assertTrue("nothing is kept once the server took it", h.entries().isEmpty())
    }

    @Test
    fun `on the older wire Retry of a turn whose answer was lost is a new message, and goes out`() = wired(authority = false) { h ->
        val controller = openChat(h)
        val params = sent(h, controller)
        assertFalse(params.containsKey("submission_id"))
        // the socket drops before the answer: as before, the turn ends as interrupted
        h.drop()
        settle()
        assertEquals(TypedChatTurn.Status.Interrupted, controller.state.value.turns.last().status)

        h.back(this, resumed("user" to "Hi", "assistant" to "Hello"))
        controller.retry()
        settle()
        val again = h.frames("prompt.submit")
        assertEquals("Retry goes out, as a new message of that wire", 2, again.size)
        assertFalse("with no id on the frame", again.last().getValue("params").jsonObject.containsKey("submission_id"))
        assertEquals("Hello again", again.last().getValue("params").jsonObject.getValue("text").jsonPrimitive.content)
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        settle()
        h.transport.frame(start("rt-1", 20, "t20"))
        h.transport.frame(delta("rt-1", 21, "Hi there"))
        h.transport.frame(complete("rt-1", 22))
        settle()
        assertEquals("Hi there", controller.state.value.turns.last().reply)
        assertEquals(TypedChatTurn.Status.Complete, controller.state.value.turns.last().status)
    }

    @Test
    fun `on the older wire a message that came back from the outbox is not sent again on its own, and Retry sends it`() = wired(authority = false) { h ->
        // a run before: the message left the phone, and the app stopped before any answer
        h.outbox.put(OutboundMessage(id = "sub-9", chat = "stored-1", server = "192.0.2.10", bot = "default", wire = "Hello again", shown = "Hello again", state = OutboundMessage.State.Sent, created = 1L))
        val controller = openChat(h)
        assertEquals("the older wire cannot tell a repeat from a new message: nothing goes on its own", 0, h.frames("prompt.submit").size)
        val turn = controller.state.value.turns.last()
        assertEquals("the turn is the person's to Retry", TypedChatTurn.Status.Interrupted, turn.status)
        assertEquals("Hello again", turn.prompt)
        assertTrue("its entry left", h.entries().isEmpty())

        controller.retry()
        settle()
        val again = h.frames("prompt.submit")
        assertEquals("Retry sends it, as a new message", 1, again.size)
        assertFalse(again.single().getValue("params").jsonObject.containsKey("submission_id"))
        assertEquals("Hello again", again.single().getValue("params").jsonObject.getValue("text").jsonPrimitive.content)
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        settle()
        h.transport.frame(start("rt-1", 20, "t20"))
        h.transport.frame(delta("rt-1", 21, "Hi there"))
        h.transport.frame(complete("rt-1", 22))
        settle()
        assertEquals("Hi there", controller.state.value.turns.last().reply)
    }

    @Test
    fun `a start that arrives while the answered message's entry leaves is the phone's own turn, one bubble`() = wired(outbox = GatedOutbox()) { h ->
        val controller = openChat(h)
        val params = sent(h, controller)
        val id = params.getValue("submission_id").jsonPrimitive.content
        val resumes = h.frames("session.resume").size
        (h.outbox as GatedOutbox).gate = CompletableDeferred()

        // the answer comes, and the turn starts while the entry is being dropped
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started","user_row_id":5}""")
        runCurrent()
        h.transport.frame(start("rt-1", 20, "t20"))
        settle()
        assertEquals("no question about any chat: the start is the phone's own, by the answer's word", resumes, h.frames("session.resume").size)
        assertEquals(listOf("Hi", "Hello again"), controller.state.value.turns.map { it.prompt })
        assertEquals(TypedChatTurn.Status.Sending, controller.state.value.turns.last().status)

        // the entry's leaving ends, and the reply streams onto that one turn
        (h.outbox as GatedOutbox).gate!!.complete(Unit)
        settle()
        h.transport.frame(delta("rt-1", 21, "Hi there"))
        settle()
        assertEquals("Hi there", controller.state.value.turns.last().reply)
        assertEquals(Submission(id, admitted = true), controller.state.value.turns.last().submission)
        assertTrue(h.entries().isEmpty())
    }

    @Test
    fun `on the older wire a start that arrives while the answered message's entry leaves is the phone's own turn, one bubble`() = wired(authority = false, outbox = GatedOutbox()) { h ->
        val controller = openChat(h)
        sent(h, controller)
        val resumes = h.frames("session.resume").size
        (h.outbox as GatedOutbox).gate = CompletableDeferred()

        h.transport.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        runCurrent()
        h.transport.frame(start("rt-1", 20, "t20"))
        settle()
        assertEquals("the answer's word is set before anything suspends, on this wire too", resumes, h.frames("session.resume").size)
        assertEquals(listOf("Hi", "Hello again"), controller.state.value.turns.map { it.prompt })
        assertEquals(TypedChatTurn.Status.Sending, controller.state.value.turns.last().status)

        (h.outbox as GatedOutbox).gate!!.complete(Unit)
        settle()
        h.transport.frame(delta("rt-1", 21, "Hi there"))
        settle()
        assertEquals("Hi there", controller.state.value.turns.last().reply)
    }

    @Test
    fun `for a repeat, a start that arrives while the entry leaves is the phone's own turn, and the word does not stay for another device's turn`() = wired(outbox = GatedOutbox()) { h ->
        // a run before: the message left the phone, and the app stopped before any answer
        h.outbox.put(OutboundMessage(id = "sub-6", chat = "stored-1", server = "192.0.2.10", bot = "default", wire = "Hello again", shown = "Hello again", state = OutboundMessage.State.Sent, created = 1L))
        val controller = openChat(h)
        assertEquals("sub-6", h.params("prompt.submit").getValue("submission_id").jsonPrimitive.content)
        val resumes = h.frames("session.resume").size
        (h.outbox as GatedOutbox).gate = CompletableDeferred()

        // Hermes had it, and the turn runs: it starts here while the entry is being dropped
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started","user_row_id":5}""")
        runCurrent()
        h.transport.frame(start("rt-1", 20, "t20"))
        settle()
        assertEquals("its own by the answer's word, before anything suspends", resumes, h.frames("session.resume").size)
        assertEquals(listOf("Hi", "Hello again"), controller.state.value.turns.map { it.prompt })
        assertEquals(Submission("sub-6", admitted = false), controller.state.value.turns.last().submission)

        // the entry's leaving ends: no rows are read, the turn is known; the screen hears Hermes has the message
        (h.outbox as GatedOutbox).gate!!.complete(Unit)
        settle()
        assertEquals(resumes, h.frames("session.resume").size)
        assertEquals(Submission("sub-6", admitted = true), controller.state.value.turns.last().submission)
        h.transport.frame(delta("rt-1", 21, "Hi the"))
        h.transport.frame(complete("rt-1", 22))
        settle()
        assertEquals("Hi the", controller.state.value.turns.last().reply)

        // a turn another device starts next is not the phone's: asked about, as any other
        h.transport.frame(start("rt-1", 30, "t30"))
        settle()
        assertEquals(resumes + 1, h.frames("session.resume").size)
        h.transport.answerLatest("session.resume", resumedRunning("From the Mac", "", "user" to "Hi", "assistant" to "Hello", "user" to "Hello again", "assistant" to "Hi the"))
        settle()
        assertEquals(listOf("Hi", "Hello again", "From the Mac"), controller.state.value.turns.map { it.prompt })
    }

    @Test
    fun `for a repeat whose start did not come, the rows read name the turn, and the word goes off for the next start`() = wired(outbox = GatedOutbox()) { h ->
        // a run before: the message left the phone, and the app stopped before any answer
        h.outbox.put(OutboundMessage(id = "sub-6", chat = "stored-1", server = "192.0.2.10", bot = "default", wire = "Hello again", shown = "Hello again", state = OutboundMessage.State.Sent, created = 1L))
        val controller = openChat(h)
        val resumes = h.frames("session.resume").size
        (h.outbox as GatedOutbox).gate = CompletableDeferred()

        // Hermes had it, and the turn runs; its start is not replayed here: the rows, read once, name it
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started","user_row_id":5}""")
        runCurrent()
        (h.outbox as GatedOutbox).gate!!.complete(Unit)
        settle()
        h.transport.answerLatest("session.resume", resumedRunning("Hello again", "", "user" to "Hi", "assistant" to "Hello"))
        settle()
        assertEquals(resumes + 1, h.frames("session.resume").size)
        assertEquals(Submission("sub-6", admitted = true), controller.state.value.turns.last().submission)
        h.transport.frame(delta("rt-1", 21, "Hi the"))
        h.transport.frame(complete("rt-1", 22))
        settle()
        assertEquals("Hi the", controller.state.value.turns.last().reply)

        // the word was for that turn: a start after it is another device's, asked about
        h.transport.frame(start("rt-1", 30, "t30"))
        settle()
        assertEquals(resumes + 2, h.frames("session.resume").size)
        h.transport.answerLatest("session.resume", resumedRunning("From the Mac", "", "user" to "Hi", "assistant" to "Hello", "user" to "Hello again", "assistant" to "Hi the"))
        settle()
        assertEquals(listOf("Hi", "Hello again", "From the Mac"), controller.state.value.turns.map { it.prompt })
    }

    /** BL-61: a reconnect replays from a watermark up to two seconds old, so events of the first reply come again. */
    @Test
    fun `a new chat's first reply has nothing twice when a replay begins before the last event shown`() = wired { h ->
        val controller = TypedChatController(h.port, backgroundScope)
        runCurrent()
        controller.edit("Hi")
        controller.send()
        runCurrent()
        h.transport.answerLatest("session.create", freshCreated)
        settle()
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        settle()
        h.transport.frame(start("rt-9", 20, "t20"))
        h.transport.frame(delta("rt-9", 21, "One "))
        h.transport.frame(delta("rt-9", 22, "two "))
        settle()
        assertEquals("One two ", controller.state.value.turns.last().reply)
        h.transport.frame(delta("rt-9", 21, "One "))
        h.transport.frame(delta("rt-9", 22, "two "))
        h.transport.frame(delta("rt-9", 23, "three"))
        settle()
        assertEquals("One two three", controller.state.value.turns.last().reply)
        h.transport.frame(complete("rt-9", 24))
        settle()
        assertEquals(TypedChatTurn.Status.Complete, controller.state.value.turns.last().status)
    }

    @Test
    fun `New chat, a message of the chat before's text, its start before the answer asks about the new chat alone`() = wired { h ->
        val controller = openChat(h)
        val resumes = h.frames("session.resume").size
        controller.newChat()
        runCurrent()
        controller.edit("Hi")
        controller.send()
        runCurrent()
        h.transport.answerLatest("session.create", freshCreated)
        settle()
        assertEquals(1, h.frames("session.create").size)
        assertEquals(1, h.frames("prompt.submit").size)

        // the turn starts before the answer: it is asked about in the chat on screen, the new one
        h.transport.frame(start("rt-9", 20, "t20"))
        settle()
        val asks = h.frames("session.resume").drop(resumes)
        assertEquals("one question, about the new chat", 1, asks.size)
        assertTrue(asks.single().toString().contains("stored-9"))
        h.transport.answerLatest("session.resume", freshRows(running = true, inflightUser = "Hi", inflightAssistant = ""))
        settle()
        assertEquals("one bubble, the message's, by its prompt", listOf("Hi"), controller.state.value.turns.map { it.prompt })
        assertEquals(TypedChatTurn.Status.Sending, controller.state.value.turns.single().status)

        h.transport.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        settle()
        h.transport.frame(delta("rt-9", 21, "Hi there"))
        h.transport.frame(complete("rt-9", 22))
        settle()
        assertEquals(listOf("Hi"), controller.state.value.turns.map { it.prompt })
        assertEquals("Hi there", controller.state.value.turns.last().reply)
        assertEquals(TypedChatTurn.Status.Complete, controller.state.value.turns.last().status)
        assertFalse("no question named the chat before", h.frames("session.resume").drop(resumes).any { it.toString().contains("stored-1") })
    }

    @Test
    fun `New chat, a message of the chat before's text, its start after the answer is its own, and asks nothing`() = wired(outbox = GatedOutbox()) { h ->
        val controller = openChat(h)
        val resumes = h.frames("session.resume").size
        controller.newChat()
        runCurrent()
        controller.edit("Hi")
        controller.send()
        runCurrent()
        h.transport.answerLatest("session.create", freshCreated)
        settle()
        (h.outbox as GatedOutbox).gate = CompletableDeferred()

        // the answer first, and the start while the entry leaves: the phone's own, with no question about any chat
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        runCurrent()
        h.transport.frame(start("rt-9", 20, "t20"))
        settle()
        assertEquals("no question about any chat, the chat before's least of all", resumes, h.frames("session.resume").size)
        assertEquals(listOf("Hi"), controller.state.value.turns.map { it.prompt })
        assertEquals(TypedChatTurn.Status.Sending, controller.state.value.turns.single().status)

        (h.outbox as GatedOutbox).gate!!.complete(Unit)
        settle()
        h.transport.frame(delta("rt-9", 21, "Hi there"))
        h.transport.frame(complete("rt-9", 22))
        settle()
        assertEquals(listOf("Hi"), controller.state.value.turns.map { it.prompt })
        assertEquals("Hi there", controller.state.value.turns.last().reply)
    }

    @Test
    fun `New chat, a turn another device starts there is asked about there, and the chat before's rows never come`() = wired { h ->
        val controller = openChat(h)
        controller.newChat()
        runCurrent()
        controller.edit("Hi")
        controller.send()
        runCurrent()
        h.transport.answerLatest("session.create", freshCreated)
        settle()
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        settle()
        h.transport.frame(start("rt-9", 20, "t20"))
        settle()
        h.transport.answerLatest("session.resume", freshRows(running = true, inflightUser = "Hi", inflightAssistant = ""))
        settle()
        h.transport.frame(delta("rt-9", 21, "Hi there"))
        h.transport.frame(complete("rt-9", 22))
        settle()
        val resumes = h.frames("session.resume").size
        assertEquals(listOf("Hi"), controller.state.value.turns.map { it.prompt })

        // another device starts a turn in the new chat: asked about there
        h.transport.frame(start("rt-9", 30, "t30"))
        settle()
        val asks = h.frames("session.resume").drop(resumes)
        assertEquals(1, asks.size)
        assertTrue(asks.single().toString().contains("stored-9"))
        h.transport.answerLatest("session.resume", freshRows(running = true, inflightUser = "From the Mac", inflightAssistant = "", "user" to "Hi", "assistant" to "Hi there"))
        settle()
        assertEquals("the new chat's turns, with the other device's running", listOf("Hi", "From the Mac"), controller.state.value.turns.map { it.prompt })
        assertEquals("Hi there", controller.state.value.turns.first().reply)
        assertFalse("the chat before was never asked about again", h.frames("session.resume").drop(resumes).any { it.toString().contains("stored-1") })
    }

    @Test
    fun `two messages in a new chat, the chat created by the first, the app stops, and the second comes back in that chat, not in the next new chat`() = runTest {
        val outbox = InMemoryMessageOutbox()
        val before = Harness(this, outbox)
        before.start()
        val first = TypedChatController(before.port, backgroundScope)
        first.edit("first")
        first.send()
        runCurrent()
        before.transport.answerLatest("session.create", freshCreated)
        settle()
        first.edit("second")
        first.send()
        runCurrent()
        val firstId = first.state.value.turns.single().submission!!.id
        val secondId = first.state.value.waiting.single().id
        assertEquals("both are the outbox's, under the chat the first message created", setOf("stored-9"), outbox.all().map { it.chat }.toSet())
        // the app stops before any answer
        before.client.stop()
        runCurrent()

        val again = Harness(this, outbox)
        again.start()
        try {
            // the run after opens the chat by its stored id, as the drawer does
            val controller = TypedChatController(again.port, backgroundScope)
            assertTrue(controller.openChat("stored-9"))
            runCurrent()
            repeat(2) {
                again.transport.answerLatest("session.resume", freshRows(running = false, inflightUser = null, inflightAssistant = ""))
                settle()
            }
            assertEquals("the one that went out goes again under its id", 1, again.frames("prompt.submit").size)
            assertEquals(firstId, again.frames("prompt.submit").single().getValue("params").jsonObject.getValue("submission_id").jsonPrimitive.content)
            assertEquals("and the second waits in that chat", listOf("second"), controller.state.value.waiting.map { it.text })
            assertEquals(secondId, controller.state.value.waiting.single().id)

            // a new chat over it has nothing of them
            controller.newChat()
            runCurrent()
            assertTrue(controller.state.value.turns.isEmpty())
            assertTrue(controller.state.value.waiting.isEmpty())
            assertTrue("nothing is kept for the next new chat", outbox.all().none { it.chat == OutboundMessage.newChat(null) })
            assertEquals(setOf(firstId, secondId), outbox.all().map { it.id }.toSet())
        } finally {
            again.client.stop()
            runCurrent()
        }
    }

    @Test
    fun `a socket that is down is waited for, and the message goes out once under its id when it is back`() = wired { h ->
        val controller = openChat(h)
        h.drop()
        val turn = run {
            controller.edit("Hello again")
            controller.send()
            runCurrent()
            controller.state.value.turns.last()
        }
        assertEquals("nothing goes out while the socket is down", 0, h.frames("prompt.submit").size)
        assertTrue("the turn says the message has not left the phone", controller.state.value.unsent)
        assertEquals(OutboundMessage.State.Waiting, h.entries().single().let { it.state })
        assertEquals(turn.submission?.id, h.entries().single().id)

        h.back(this, resumed("user" to "Hi", "assistant" to "Hello"))
        assertEquals("once the socket is up: sent once", 1, h.frames("prompt.submit").size)
        assertEquals(turn.submission?.id, h.params("prompt.submit").getValue("submission_id").jsonPrimitive.content)
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started","user_row_id":5}""")
        settle()
        assertFalse("and it is a turn like any other from here", controller.state.value.unsent)
        assertEquals(Submission(turn.submission!!.id, admitted = true), controller.state.value.turns.last().submission)
        assertTrue(h.entries().isEmpty())
    }

    @Test
    fun `a lost answer sends the same frame again under the same id once the connection is back`() = wired { h ->
        val controller = openChat(h)
        val params = sent(h, controller)
        val id = params.getValue("submission_id").jsonPrimitive.content
        // the socket drops before the answer: the frame may or may not have reached Hermes
        h.drop()
        assertEquals("the entry says it went out, and no answer is known", OutboundMessage.State.Sent, h.entries().single().state)
        assertTrue("the turn is not ended as interrupted", controller.state.value.busy)
        assertTrue(controller.state.value.unsent)

        h.back(this, resumed("user" to "Hi", "assistant" to "Hello"))
        advanceTimeBy(300)
        runCurrent()
        val again = h.frames("prompt.submit")
        assertEquals("sent again, once", 2, again.size)
        assertEquals("under the same id", id, again.last().getValue("params").jsonObject.getValue("submission_id").jsonPrimitive.content)
        assertEquals("and with the same text", "Hello again", again.last().getValue("params").jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals("the same message still: one entry, one id", id, h.entries().single().id)

        // Hermes answers the repeat with the admission of the first: the turn started while the socket was down, and
        // has its text so far
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started","user_row_id":5}""")
        settle()
        h.transport.answerLatest("session.resume", resumedRunning("Hello again", "Hi the", "user" to "Hi", "assistant" to "Hello"))
        settle()
        assertEquals(Submission(id, admitted = true), controller.state.value.turns.last().submission)
        assertTrue(h.entries().isEmpty())
        assertEquals("one bubble, the message's", listOf("Hi", "Hello again"), controller.state.value.turns.map { it.prompt })
        assertEquals("Hi the", controller.state.value.turns.last().reply)

        // the rest of the reply streams onto it, onto this send
        h.transport.frame(delta("rt-1", 21, "re"))
        h.transport.frame(complete("rt-1", 22))
        settle()
        assertEquals("Hi there", controller.state.value.turns.last().reply)
        assertEquals("and nothing is sent a third time", 2, h.frames("prompt.submit").size)
    }

    @Test
    fun `a repeat answered terminal ends with the rows, and nothing is sent again`() = wired { h ->
        val controller = openChat(h)
        val params = sent(h, controller)
        val id = params.getValue("submission_id").jsonPrimitive.content
        h.drop()
        h.back(this, resumed("user" to "Hi", "assistant" to "Hello"))
        advanceTimeBy(300)
        runCurrent()
        assertEquals(2, h.frames("prompt.submit").size)
        val resumes = h.frames("session.resume").size

        // Hermes had it: the turn ran and ended while the socket was down
        h.transport.answerLatest("prompt.submit", """{"status":"queued","admission":"terminal"}""")
        settle()
        assertEquals("Hermes' word is the screen's before the rows are read: the message is admitted", Submission(id, admitted = true), controller.state.value.turns.last().submission)
        // the rows are read once, and they are the turn
        h.transport.answerLatest("session.resume", resumed("user" to "Hi", "assistant" to "Hello", "user" to "Hello again", "assistant" to "Done by then"))
        settle()
        val state = controller.state.value
        assertEquals(listOf("Hi", "Hello again"), state.turns.map { it.prompt })
        assertEquals("Done by then", state.turns.last().reply)
        assertEquals(TypedChatTurn.Status.Complete, state.turns.last().status)
        assertFalse(state.busy)
        assertTrue("nothing is owed for it", h.entries().isEmpty())
        assertEquals("the transcript was read once for it", resumes + 1, h.frames("session.resume").size)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals("and nothing is sent again", 2, h.frames("prompt.submit").size)
    }

    @Test
    fun `a repeat answered unknown ends the turn as interrupted with its text, and Retry is a new message`() = wired { h ->
        // the message left the phone, and was lost with a restart: no row holds it
        h.outbox.put(OutboundMessage(id = "sub-8", chat = "stored-1", server = "192.0.2.10", bot = "default", wire = "the logs", shown = "the logs", state = OutboundMessage.State.Sent, created = 1L))
        val controller = openChat(h, resumed("user" to "Hi", "assistant" to "Hello"))
        assertEquals("sub-8", h.params("prompt.submit").getValue("submission_id").jsonPrimitive.content)

        h.transport.answerLatest("prompt.submit", """{"status":"queued","admission":"unknown"}""")
        settle()
        // the rows are read once, and do not hold it
        h.transport.answerLatest("session.resume", resumed("user" to "Hi", "assistant" to "Hello"))
        settle()
        val turn = controller.state.value.turns.last()
        assertEquals(TypedChatTurn.Status.Interrupted, turn.status)
        assertEquals("the logs", turn.prompt)
        assertEquals("Hermes' word was heard first: the message is its own from here, and the text rules ended the turn", Submission("sub-8", admitted = true), turn.submission)
        assertTrue("nothing is owed for it", h.entries().isEmpty())

        controller.retry()
        settle()
        val again = h.frames("prompt.submit")
        assertEquals(2, again.size)
        assertNotEquals("a new id: the same one would be answered unknown for good", "sub-8", again.last().getValue("params").jsonObject.getValue("submission_id").jsonPrimitive.content)
        assertEquals("the logs", again.last().getValue("params").jsonObject.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun `a message that went without an answer goes again under its id when its chat is opened again`() = wired { h ->
        // a run before: the message left the phone, and the app stopped before any answer
        h.outbox.put(OutboundMessage(id = "sub-7", chat = "stored-1", server = "192.0.2.10", bot = "default", wire = "Hello again", shown = "Hello again", state = OutboundMessage.State.Sent, created = 1L))

        // the rows end in the turn before: the message is not among them
        val controller = openChat(h)
        assertEquals("sent again under its own id, as the chat opens", "sub-7", h.params("prompt.submit").getValue("submission_id").jsonPrimitive.content)
        assertEquals("and with the text that went out the first time", "Hello again", h.params("prompt.submit").getValue("text").jsonPrimitive.content)
        val state = controller.state.value
        assertEquals(listOf("Hi", "Hello again"), state.turns.map { it.prompt })
        assertEquals(Submission("sub-7", admitted = false), state.turns.last().submission)
        assertTrue(state.busy)

        // Hermes had it, and the turn runs: the rows, read once more, name the turn, and it is the phone's own from here
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started","user_row_id":5}""")
        settle()
        h.transport.answerLatest("session.resume", resumedRunning("Hello again", "Hi the", "user" to "Hi", "assistant" to "Hello"))
        settle()
        assertEquals(listOf("Hi", "Hello again"), controller.state.value.turns.map { it.prompt })
        assertEquals(Submission("sub-7", admitted = true), controller.state.value.turns.last().submission)
        assertEquals("Hi the", controller.state.value.turns.last().reply)
        assertTrue(h.entries().isEmpty())
        h.transport.frame(delta("rt-1", 21, "re"))
        h.transport.frame(complete("rt-1", 22))
        settle()
        assertEquals("the reply's end streams onto it", "Hi there", controller.state.value.turns.last().reply)
    }

    @Test
    fun `a message that left goes again under its id whatever the rows say, and Hermes' word decides`() = wired { h ->
        // "yes" after "yes": the rows end in a turn of the same text, which may be this message's or another's
        h.outbox.put(OutboundMessage(id = "sub-8", chat = "stored-1", server = "192.0.2.10", bot = "default", wire = "yes", shown = "yes", state = OutboundMessage.State.Sent, created = 1L))
        val controller = openChat(h, resumed("user" to "Hi", "assistant" to "Hello", "user" to "yes", "assistant" to "Done"))

        assertEquals("the text decides nothing: it is submitted again under its own id", "sub-8", h.params("prompt.submit").getValue("submission_id").jsonPrimitive.content)
        assertEquals("as a bubble of its own under the rows", listOf("Hi", "yes", "yes"), controller.state.value.turns.map { it.prompt })
        assertEquals(Submission("sub-8", admitted = false), controller.state.value.turns.last().submission)

        // Hermes had it: it is the turn the rows end in (the repeat is answered terminal), and the rows are the truth
        h.transport.answerLatest("prompt.submit", """{"status":"queued","admission":"terminal"}""")
        settle()
        h.transport.answerLatest("session.resume", resumed("user" to "Hi", "assistant" to "Hello", "user" to "yes", "assistant" to "Done"))
        settle()
        val state = controller.state.value
        assertEquals("the bubble goes: one turn of that message", listOf("Hi", "yes"), state.turns.map { it.prompt })
        assertEquals("Done", state.turns.last().reply)
        assertEquals(TypedChatTurn.Status.Complete, state.turns.last().status)
        assertTrue("its entry leaves", h.entries().isEmpty())
        assertEquals("and nothing is sent again", 1, h.frames("prompt.submit").size)
    }

    @Test
    fun `a row that runs with the entry's prompt is its turn at once`() = wired { h ->
        h.outbox.put(OutboundMessage(id = "sub-8", chat = "stored-1", server = "192.0.2.10", bot = "default", wire = "yes", shown = "yes", state = OutboundMessage.State.Sent, created = 1L))
        val controller = openChat(h, resumedRunning("yes", "Wor", "user" to "Hi", "assistant" to "Hello"))
        // a chat with a turn running is asked about once more as it is joined
        if (h.transport.sent.count { it.contains("\"session.resume\"") } > 2) {
            h.answerRequest(4, resumedRunning("yes", "Wor", "user" to "Hi", "assistant" to "Hello"))
            settle()
        }
        assertEquals("one bubble: the running row is the message's turn", listOf("Hi", "yes"), controller.state.value.turns.map { it.prompt })
        assertEquals(Submission("sub-8", admitted = false), controller.state.value.turns.last().submission)
        assertEquals("sub-8", h.params("prompt.submit").getValue("submission_id").jsonPrimitive.content)

        // the repeat says started: the turn is the phone's own from here; the rows name it, when the join did not yet
        val resumes = h.frames("session.resume").size
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started","user_row_id":5}""")
        settle()
        if (h.frames("session.resume").size > resumes) {
            h.transport.answerLatest("session.resume", resumedRunning("yes", "Wor", "user" to "Hi", "assistant" to "Hello"))
            settle()
        }
        assertEquals(Submission("sub-8", admitted = true), controller.state.value.turns.last().submission)
        h.transport.frame(delta("rt-1", 21, "king"))
        settle()
        h.transport.frame(complete("rt-1", 22))
        settle()
        assertEquals("Working", controller.state.value.turns.last().reply)
        assertTrue(h.entries().isEmpty())
    }

    @Test
    fun `a message sent while a stored chat opens is kept under that chat before the open lands`() = wired { h ->
        // a new chat is on screen; a stored one is asked for and its resume is not answered yet
        val controller = TypedChatController(h.port, backgroundScope)
        assertTrue(controller.openChat("stored-1"))
        settle()
        controller.edit("typed while it opens")
        controller.send()
        runCurrent()
        val id = controller.state.value.waiting.single().id
        assertEquals("kept at once for the chat being opened", "stored-1", h.entries().single().chat)
        assertEquals(id, h.entries().single().id)
        assertEquals(OutboundMessage.State.Waiting, h.entries().single().state)
        assertEquals("nothing is sent", 0, h.frames("prompt.submit").size)

        h.answerRequest(2, resumed("user" to "Hi", "assistant" to "Hello"))
        settle()
        h.answerRequest(3, resumed("user" to "Hi", "assistant" to "Hello"))
        settle()
        assertEquals("it goes to it once it is open, under its id", id, h.params("prompt.submit").getValue("submission_id").jsonPrimitive.content)
        assertEquals("and is the chat's turn, once", listOf("Hi", "typed while it opens"), controller.state.value.turns.map { it.prompt })
    }

    @Test
    fun `a message sent while the chat a launch restores is read is kept under that chat`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        controller.edit("typed at the launch")
        controller.send()
        runCurrent()
        assertEquals("kept at once for the chat being restored", "stored-1", h.entries().single().chat)
        h.answerRequest(2, resumed("user" to "Hi", "assistant" to "Hello"))
        settle()
        h.answerRequest(3, resumed("user" to "Hi", "assistant" to "Hello"))
        settle()
        assertEquals(listOf("Hi", "typed at the launch"), controller.state.value.turns.map { it.prompt })
        assertEquals("once", 1, h.frames("prompt.submit").size)
    }

    @Test
    fun `the key of the default bot's new chat is the same before the roster is known and after it`() = wired { h ->
        // typed into a new chat before the roster was known, with no connection; the app stopped
        h.outbox.put(OutboundMessage(id = "sub-10", chat = OutboundMessage.newChat(null), shown = "first words", wire = "", state = OutboundMessage.State.Waiting, created = 1L))
        h.drop()
        // the roster lands: the bot's name is the default bot's own from here
        h.profile = "Karga"
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        assertEquals("it comes back in the default bot's new chat", "first words", controller.state.value.turns.last().prompt)
    }

    @Test
    fun `a send cancelled before its close leaves no channel behind for the port's next word`() = wired { h ->
        val controller = openChat(h)
        val watched = mutableListOf<TypedChatUpdate>()
        backgroundScope.launch { h.port.watch().collect { watched += it } }
        settle()
        h.transport.answerLatest("session.resume", resumed("user" to "Hi", "assistant" to "Hello"))
        settle()
        sent(h, controller)
        // the send is cancelled while its answer is still awaited: the screen gave the message up
        controller.stop()
        runCurrent()
        // a card Hermes asks for now, whose answer Hermes refuses: the word goes to the watch, and nothing is thrown
        h.transport.frame(approvalAsked("srq-40", "apr-40"))
        settle()
        assertTrue("the card is known", h.port.answer("srq-40", TurnApprovalAnswer.Once))
        settle()
        h.transport.refuseLatest("approval.respond", 5004, "approval tool failed")
        settle()
        assertEquals(TypedChatUpdate.AnswerRefused("srq-40"), watched.last())
    }

    @Test
    fun `a message that never left comes back to the line of a new chat, and goes when the connection is back`() = wired { h ->
        // typed into a chat that did not exist yet, with no connection; the app stopped
        h.outbox.put(OutboundMessage(id = "sub-9", chat = OutboundMessage.newChat(null), shown = "first words", wire = "", state = OutboundMessage.State.Waiting, created = 1L))
        h.drop()
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        // a launch's restore of a chat without a record answers None
        assertEquals("and goes at once, as nothing runs: the turn waits for the connection", "first words", controller.state.value.turns.last().prompt)
        assertTrue(controller.state.value.unsent)
        assertEquals(0, h.frames("prompt.submit").size)

        h.back(this)
        // the chat is created for it: the entry becomes the new chat's
        h.transport.answerLatest("session.create", """{"session_id":"rt-5","stored_session_id":"stored-5","message_count":0,"messages":[],"info":{}}""")
        settle()
        val frame = h.params("prompt.submit")
        assertEquals("sub-9", frame.getValue("submission_id").jsonPrimitive.content)
        assertEquals("rt-5", frame.getValue("session_id").jsonPrimitive.content)
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started","user_row_id":5}""")
        settle()
        assertEquals(Submission("sub-9", admitted = true), controller.state.value.turns.last().submission)
        assertTrue(h.entries().isEmpty())
    }
    @Test
    fun `an answer that never comes with the socket up is asked again under the same id`() = wired(rpcTimeoutMs = 1_000L) { h ->
        val controller = openChat(h)
        val params = sent(h, controller)
        val id = params.getValue("submission_id").jsonPrimitive.content
        advanceTimeBy(1_000L - 1)
        runCurrent()
        assertEquals("not before the call's time is up", 1, h.frames("prompt.submit").size)
        advanceTimeBy(1)
        runCurrent()
        assertTrue("the turn is not ended as interrupted", controller.state.value.busy)
        assertEquals(OutboundMessage.State.Sent, h.entries().single().state)
        advanceTimeBy(300)
        runCurrent()
        val again = h.frames("prompt.submit")
        assertEquals("asked again, once the call timed out", 2, again.size)
        assertEquals("under the same id", id, again.last().getValue("params").jsonObject.getValue("submission_id").jsonPrimitive.content)
        // it had landed the first time: the turn runs, and the rows say so
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started","user_row_id":5}""")
        settle()
        h.transport.answerLatest("session.resume", resumedRunning("Hello again", "", "user" to "Hi", "assistant" to "Hello"))
        settle()
        assertEquals(Submission(id, admitted = true), controller.state.value.turns.last().submission)
        assertTrue(h.entries().isEmpty())
    }

    @Test
    fun `offline, two messages wait, and connected both go in order, the second after the first has ended`() = wired { h ->
        val controller = openChat(h)
        h.drop()
        controller.edit("first")
        controller.send()
        runCurrent()
        controller.edit("second")
        controller.send()
        runCurrent()
        val first = controller.state.value.turns.last().submission!!.id
        val second = controller.state.value.waiting.single().id
        assertTrue(controller.state.value.unsent)
        assertEquals("both are the outbox's: the first Sent when it goes, the second Waiting until then", setOf(first, second), h.entries().map { it.id }.toSet())
        assertEquals(0, h.frames("prompt.submit").size)

        h.back(this, resumed("user" to "Hi", "assistant" to "Hello"))
        val frames = h.frames("prompt.submit")
        assertEquals("the first goes alone", 1, frames.size)
        assertEquals(first, frames.single().getValue("params").jsonObject.getValue("submission_id").jsonPrimitive.content)
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started","user_row_id":5}""")
        settle()
        assertEquals("the second waits for the first's end", 1, h.frames("prompt.submit").size)

        h.transport.frame(start("rt-1", 20, "t20"))
        h.transport.frame(delta("rt-1", 21, "One is done"))
        h.transport.frame(complete("rt-1", 22))
        settle()
        val both = h.frames("prompt.submit")
        assertEquals(2, both.size)
        assertEquals("the second goes after it, under its own id", second, both.last().getValue("params").jsonObject.getValue("submission_id").jsonPrimitive.content)
        assertEquals(listOf("Hi", "first", "second"), controller.state.value.turns.map { it.prompt })
        h.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started","user_row_id":6}""")
        settle()
        assertTrue(h.entries().isEmpty())
    }

    @Test
    fun `the app stopped with one message out and one waiting, and both go once, in order, when the chat opens again`() = runTest {
        val outbox = InMemoryMessageOutbox()
        val before = Harness(this, outbox)
        before.start()
        val first = openChat(before)
        val firstId = sent(before, first, "the logs").getValue("submission_id").jsonPrimitive.content
        first.edit("and the backups")
        first.send()
        runCurrent()
        val secondId = first.state.value.waiting.single().id
        assertEquals(OutboundMessage.State.Sent, outbox.of("stored-1").first { it.id == firstId }.state)
        assertEquals(OutboundMessage.State.Waiting, outbox.of("stored-1").first { it.id == secondId }.state)
        // the app stops: no answer came, and nothing of this run goes on
        before.client.stop()
        runCurrent()

        val again = Harness(this, outbox)
        again.start()
        try {
            val controller = openChat(again)
            val frames = again.frames("prompt.submit")
            assertEquals("the one that went out goes again, under its id; the other waits", 1, frames.size)
            assertEquals(firstId, frames.single().getValue("params").jsonObject.getValue("submission_id").jsonPrimitive.content)
            assertEquals("and with the text that went out the first time", "the logs", frames.single().getValue("params").jsonObject.getValue("text").jsonPrimitive.content)
            assertEquals(listOf("Hi", "the logs"), controller.state.value.turns.map { it.prompt })
            assertEquals(listOf("and the backups"), controller.state.value.waiting.map { it.text })

            again.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started","user_row_id":5}""")
            settle()
            again.transport.answerLatest("session.resume", resumedRunning("the logs", "", "user" to "Hi", "assistant" to "Hello"))
            settle()
            again.transport.frame(delta("rt-1", 21, "Logged"))
            again.transport.frame(complete("rt-1", 22))
            settle()
            val both = again.frames("prompt.submit")
            assertEquals(2, both.size)
            assertEquals(secondId, both.last().getValue("params").jsonObject.getValue("submission_id").jsonPrimitive.content)
            assertEquals(listOf("Hi", "the logs", "and the backups"), controller.state.value.turns.map { it.prompt })
            again.transport.answerLatest("prompt.submit", """{"status":"streaming","admission":"started","user_row_id":6}""")
            settle()
            assertTrue(outbox.all().isEmpty())
        } finally {
            again.client.stop()
            runCurrent()
        }
    }

    @Test
    fun `a message that goes into a new chat because the old one is gone gets a new id there`() = wired { h ->
        val controller = openChat(h)
        val params = sent(h, controller)
        val id = params.getValue("submission_id").jsonPrimitive.content
        h.transport.refuseLatest("prompt.submit", 4001, "not_found", """{"reason":"not_found"}""")
        settle()
        h.transport.refuseLatest("session.resume", 4001, "not_found", """{"reason":"not_found"}""")
        settle()
        h.transport.answerLatest("session.create", """{"session_id":"rt-9","stored_session_id":"stored-9","message_count":0,"messages":[],"info":{}}""")
        settle()
        val again = h.frames("prompt.submit")
        assertEquals(2, again.size)
        val newId = again.last().getValue("params").jsonObject.getValue("submission_id").jsonPrimitive.content
        assertTrue("a new id for a new chat: the old one is the gone chat's", newId.isNotEmpty() && newId != id)
        assertEquals("one bubble, the message's", listOf("Hi", "Hello again"), controller.state.value.turns.map { it.prompt })
        assertEquals("the entry is the new chat's", "stored-9", h.entries().single().chat)
        assertEquals(newId, h.entries().single().id)
        assertEquals(Submission(newId, admitted = false), controller.state.value.turns.last().submission)
    }

    @Test
    fun `a deleted chat takes its entries with it`() = wired { h ->
        h.outbox.put(OutboundMessage(id = "old-1", chat = "stored-1", server = "192.0.2.10", bot = "default", shown = "never went", wire = "", state = OutboundMessage.State.Waiting, created = 1L))
        h.outbox.put(OutboundMessage(id = "other-1", chat = "stored-2", server = "192.0.2.10", bot = "default", shown = "another chat's", wire = "", state = OutboundMessage.State.Waiting, created = 1L))
        val deleted = async { h.port.deleteChat("stored-1", "key") }
        runCurrent()
        // the authority's wire: the fences are read, then the fenced write
        h.transport.answerLatest("session.resume", """{"session_id":"stored-1","stored_session_id":"stored-1","revision":3,"execution_generation":1,"info":{"desktop_protocol":"hermes-gateway-v1"}}""")
        runCurrent()
        h.transport.answerLatest("session.mutate", """{"session_id":"stored-1","revision":4,"execution_generation":1,"operation":"delete","deleted_ids":["stored-1"]}""")
        runCurrent()
        assertEquals(ChatDeleteResult.Deleted, deleted.await())
        assertEquals(listOf("other-1"), h.entries().map { it.id })
    }
}
