package com.karga.android.ui.karga.chat

import android.app.Application
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.BotRouting
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.GatewayClient
import com.karga.android.net.InMemorySessionStore
import com.karga.android.net.InMemoryWatermarks
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.SessionStore
import com.karga.android.net.TestFrames
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.SettingResult
import com.karga.android.ui.chat.TurnApprovalAnswer
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Answers the newest frame of [method] on this socket with a refusal, as Hermes does; [data] is the error's data. */
private fun ScriptedTransport.refuseLatest(method: String, code: Int, message: String, data: String? = null) {
    val request = sent.last { it.contains("\"$method\"") }
    val id = Json.parseToJsonElement(request).jsonObject.getValue("id").jsonPrimitive.content
    val error = buildJsonObject {
        put("code", code)
        put("message", message)
        data?.let { put("data", Json.parseToJsonElement(it)) }
    }
    frame("""{"jsonrpc":"2.0","id":$id,"error":$error}""")
}

/** Hermes 1.0's refusal of a socket that is not attached to the chat it submits to (`gateway/session_contract.py`). */
private const val RESUME_REQUIRED = """{"reason":"permission_denied","field":"subscription","detail":"resume required"}"""

/**
 * A refusal never moves the user into a new chat (BL-07), through the real client over a scripted socket. Hermes 1.0
 * answers every refusal of a session verb with 4001 and says why; the port read any 4001 as "the session is gone",
 * forgot the chat and sent the message into a new one, where the bot knows nothing of the conversation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GatewayChatRefusalTest {

    /** The chat port over a scripted socket: the test answers every request exactly once. */
    private class Harness(val scope: TestScope, val routing: BotRouting? = null) {
        val transport = ScriptedTransport()
        val client = GatewayClient(
            transport = transport,
            watermarks = InMemoryWatermarks(),
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
            routing = routing,
        )
        val clients = MutableStateFlow<GatewayClient?>(client)
        val sessions = InMemorySessionStore()
        val port = GatewayChatPort(clients, sessions, scope = scope.backgroundScope)

        fun start() {
            client.start()
            scope.runCurrent()
            transport.frame(TestFrames.gatewayReady("e2"))
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            scope.runCurrent()
            assertTrue("the socket is up", client.status.value is com.karga.android.net.TransportStatus.Online)
        }

        fun frames(method: String): List<JsonObject> =
            transport.sent.filter { it.contains("\"$method\"") }.map { Json.parseToJsonElement(it).jsonObject }

        fun answerLatest(method: String, result: String) {
            transport.frame(TestFrames.respondTo(transport.sent.last { it.contains("\"$method\"") }, result))
        }

        fun refuseLatest(method: String, code: Int, message: String, data: String? = null) =
            transport.refuseLatest(method, code, message, data)

        fun params(method: String): JsonObject = frames(method).last().getValue("params").jsonObject

        /** The session a frame names; null when it names none. */
        fun sessionOf(frame: JsonObject): String? = frame["params"]?.jsonObject?.get("session_id")?.jsonPrimitive?.content
    }

    private fun wired(routing: BotRouting? = null, body: suspend TestScope.(Harness) -> Unit) = runTest {
        val h = Harness(this, routing)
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
    private fun resumed(vararg rows: Pair<String, String>): String {
        val messages = rows.joinToString(",") { (role, text) -> """{"role":"$role","text":"$text"}""" }
        return """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":${rows.size},"messages":[$messages],"running":false,"info":{}}"""
    }

    /** A `message.start` as Hermes sends it, on [session]. */
    private fun start(session: String, seq: Long, turn: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"$session","seq":$seq,"payload":{"turn_id":"$turn"}}}"""

    /** A piece of the reply a server sent without its stamps. */
    private fun delta(session: String, seq: Long, text: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"$session","seq":$seq,""" +
            """"payload":{"text":"$text"}}}"""

    /** An approval Hermes asks for, in the captured shape (contract fixture), on the open chat's session. */
    private fun approvalAsked(srq: String, approvalId: String) =
        "{\"jsonrpc\":\"2.0\",\"id\":\"$srq\",\"method\":\"approval\",\"params\":{" +
            "\"session_id\":\"rt-1\",\"request_id\":\"$approvalId\",\"command\":\"rm -rf build\"," +
            "\"description\":\"Deletes the build folder\",\"choices\":[\"once\",\"session\",\"always\",\"deny\"]," +
            "\"tool_name\":\"bash\",\"allow_session\":true,\"allow_permanent\":false}}"

    /** Answers the request the client sent as [id], once, as the server does. */
    private fun answerRequest(h: Harness, id: Int, result: String) {
        val wire = h.transport.sent.first { Regex("\"id\":$id[,}]").containsMatchIn(it) }
        h.transport.frame(TestFrames.respondTo(wire, result))
    }

    /**
     * The chat as the screen opens it at a launch: the stored chat resumed for its rows and followed by the watcher,
     * one turn in the transcript. The number of `session.resume` frames sent so far is [joined].
     */
    private data class Opened(val controller: TypedChatController, val joined: Int)

    private suspend fun TestScope.openChat(h: Harness): Opened {
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        // asked about twice: by the watcher and for its rows
        val idle = resumed("user" to "Hi", "assistant" to "Hello")
        answerRequest(h, 2, idle)
        answerRequest(h, 3, idle)
        settle()
        assertEquals(1, controller.state.value.turns.size)
        return Opened(controller, h.frames("session.resume").size)
    }

    /** The message leaves the phone, and the server refuses it. */
    private fun TestScope.refused(h: Harness, controller: TypedChatController, code: Int, message: String, data: String?) {
        controller.edit("Hello again")
        controller.send()
        runCurrent()
        assertEquals("sent once, on the chat's runtime id", "rt-1", h.sessionOf(h.frames("prompt.submit").single()))
        h.refuseLatest("prompt.submit", code, message, data)
        settle()
    }

    @Test
    fun `resume required on submit resumes the stored chat once and sends the message again under the id the server gives`() =
        wired { h ->
            val (controller, joined) = openChat(h)
            refused(h, controller, 4001, "permission_denied", RESUME_REQUIRED)

            // the stored chat is resumed once, without its transcript; no chat is opened
            val resumes = h.frames("session.resume")
            assertEquals("the launch's, and one more", joined + 1, resumes.size)
            val resume = resumes.last().getValue("params").jsonObject
            assertEquals("stored-1", resume.getValue("session_id").jsonPrimitive.content)
            assertEquals(true, resume["omit_messages"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(true, resume["defer_history"]?.jsonPrimitive?.booleanOrNull)
            assertEquals("no new chat", 0, h.frames("session.create").size)
            h.answerLatest("session.resume", """{"session_id":"rt-2","stored_session_id":"stored-1"}""")
            settle()

            val again = h.frames("prompt.submit")
            assertEquals("sent again, once", 2, again.size)
            assertEquals("the same message, on the runtime id the resume gave", "rt-2", h.sessionOf(again.last()))
            assertEquals(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-2"), h.sessions.own())
            assertEquals("stored-1", h.port.openStoredChat.value)
            // the turn on screen is the one bubble, still sending: nothing flickered
            val state = controller.state.value
            // BL-11: the message has its identity from the tap, which this leaves out
            assertEquals(listOf(TypedChatTurn("Hello again", "", wire = "Hello again", madeHere = true)), state.turns.drop(1).map { it.copy(submission = null, sentAs = null) })
            assertTrue(state.busy)
            assertEquals("and nothing is said about the chat", null, state.composerNote)

            // the reply comes on the new runtime id, onto that bubble
            h.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
            settle()
            h.transport.frame(start("rt-2", 20, "t20"))
            h.transport.frame(delta("rt-2", 21, "Hello"))
            settle()
            assertEquals(listOf("Hi", "Hello again"), controller.state.value.turns.map { it.prompt })
            assertEquals("Hello", controller.state.value.turns.last().reply)
            assertEquals("asked about nothing else", joined + 1, h.frames("session.resume").size)
        }

    @Test
    fun `not_found on submit asks for the stored chat first, and opens a new one only when that is gone too, saying so`() =
        wired { h ->
            val (controller, joined) = openChat(h)
            refused(h, controller, 4001, "not_found", """{"reason":"not_found"}""")

            // the stored chat is asked for first
            val resumes = h.frames("session.resume")
            assertEquals(joined + 1, resumes.size)
            assertEquals("stored-1", resumes.last().getValue("params").jsonObject.getValue("session_id").jsonPrimitive.content)
            assertEquals("no chat is opened before that answer", 0, h.frames("session.create").size)
            // the chat itself is gone
            h.refuseLatest("session.resume", 4001, "not_found", """{"reason":"not_found"}""")
            settle()

            assertEquals(listOf(TypedChatTurn("Hello again", "", wire = "Hello again", madeHere = true)), controller.state.value.turns.drop(1).map { it.copy(submission = null, sentAs = null) })
            assertEquals("said as the chat is found gone, before another is opened", KargaChatCopy.CHAT_GONE_NEW_CHAT, controller.state.value.composerNote)
            h.answerLatest("session.create", """{"session_id":"rt-9","stored_session_id":"stored-9","message_count":0,"messages":[],"info":{}}""")
            settle()
            assertEquals("the message goes into the new chat, once more", "rt-9", h.sessionOf(h.frames("prompt.submit").last()))
            assertEquals(2, h.frames("prompt.submit").size)
            assertEquals(SessionStore.OwnSession(storedSessionId = "stored-9", runtimeSessionId = "rt-9", mintedShell = true), h.sessions.own())
            assertEquals("stored-9", h.port.openStoredChat.value)
            // and the screen says so, in one line above the composer, on the same bubble as before
            val state = controller.state.value
            assertEquals(KargaChatCopy.CHAT_GONE_NEW_CHAT, state.composerNote)
            assertEquals(listOf("Hi", "Hello again"), state.turns.map { it.prompt })
            assertTrue(state.busy)
        }

    @Test
    fun `the line about the new chat goes by itself`() = wired { h ->
        val (controller, _) = openChat(h)
        refused(h, controller, 4001, "not_found", """{"reason":"not_found"}""")
        h.refuseLatest("session.resume", 4001, "not_found", """{"reason":"not_found"}""")
        settle()
        h.answerLatest("session.create", """{"session_id":"rt-9","stored_session_id":"stored-9","message_count":0,"messages":[],"info":{}}""")
        settle()
        assertEquals(KargaChatCopy.CHAT_GONE_NEW_CHAT, controller.state.value.composerNote)
        advanceTimeBy(4_000L + 1)
        runCurrent()
        assertEquals("gone with the other lines above the composer", null, controller.state.value.composerNote)
    }

    @Test
    fun `runtime_draining on submit is asked again in the same chat, and ends as failed when the server stays busy`() =
        wired { h ->
            val (controller, joined) = openChat(h)
            refused(h, controller, 4001, "runtime_draining", """{"reason":"runtime_draining","detail":"the profile is still starting"}""")

            // nothing is sent again at once, and nothing is opened or resumed: the same chat waits
            assertEquals(1, h.frames("prompt.submit").size)
            assertEquals("the turn keeps its working line", listOf(TypedChatTurn("Hello again", "", wire = "Hello again", madeHere = true)), controller.state.value.turns.drop(1).map { it.copy(submission = null, sentAs = null) })
            assertTrue(controller.state.value.busy)
            advanceTimeBy(2_000L - 1)
            runCurrent()
            assertEquals(1, h.frames("prompt.submit").size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, h.frames("prompt.submit").size)

            h.refuseLatest("prompt.submit", 4001, "runtime_draining", """{"reason":"runtime_draining"}""")
            runCurrent()
            advanceTimeBy(4_000L - 1)
            runCurrent()
            assertEquals(2, h.frames("prompt.submit").size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(3, h.frames("prompt.submit").size)

            h.refuseLatest("prompt.submit", 4001, "runtime_draining", """{"reason":"runtime_draining"}""")
            runCurrent()
            advanceTimeBy(8_000L - 1)
            runCurrent()
            assertEquals("asked three times more, no sooner", 3, h.frames("prompt.submit").size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(4, h.frames("prompt.submit").size)
            h.refuseLatest("prompt.submit", 4001, "runtime_draining", """{"reason":"runtime_draining"}""")
            settle()

            // then the refusal stands: the turn is Failed with Hermes' own words, not interrupted
            val state = controller.state.value
            assertFalse(state.busy)
            assertEquals(TypedChatTurn.Status.Failed, state.turns.last().status)
            assertEquals("runtime_draining", state.turns.last().failure)
            assertEquals("all four went to the same chat, and none other was opened", listOf("rt-1", "rt-1", "rt-1", "rt-1"), h.frames("prompt.submit").map { h.sessionOf(it) })
            assertEquals("only the launch's resumes", joined, h.frames("session.resume").size)
            assertEquals(0, h.frames("session.create").size)
            assertEquals(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"), h.sessions.own())
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals("asked no further", 4, h.frames("prompt.submit").size)
        }

    @Test
    fun `a server that is busy once takes the message at the second try`() = wired { h ->
        val (controller, _) = openChat(h)
        refused(h, controller, 4001, "runtime_draining", """{"reason":"runtime_draining"}""")
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(2, h.frames("prompt.submit").size)
        h.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        settle()
        h.transport.frame(start("rt-1", 20, "t20"))
        settle()
        assertTrue(controller.state.value.busy)
        assertEquals("one bubble, the first one's", listOf("Hi", "Hello again"), controller.state.value.turns.map { it.prompt })
        assertEquals("asked no further", 2, h.frames("prompt.submit").size)
    }

    @Test
    fun `a refusal that stands ends the turn as failed with Hermes' reason, with no resume and no new chat`() = wired { h ->
        val (controller, joined) = openChat(h)
        refused(h, controller, 4001, "invalid_params", """{"reason":"invalid_params","fields":{"text":"unknown field"}}""")

        val state = controller.state.value
        assertFalse("the turn is over", state.busy)
        assertEquals(TypedChatTurn.Status.Failed, state.turns.last().status)
        assertEquals("invalid_params", state.turns.last().failure)
        assertEquals("the prompt stays for Retry", "Hello again", state.turns.last().prompt)
        assertEquals("no resume: the chat is attached, the server refused the message itself", joined, h.frames("session.resume").size)
        assertEquals(0, h.frames("session.create").size)
        assertEquals(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"), h.sessions.own())
        assertEquals("nothing is said about the chat", null, state.composerNote)
    }

    @Test
    fun `the send's flow ends with the failure, not with an exception`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val seen = mutableListOf<TypedChatUpdate>()
        var ended: Throwable? = null
        var closed = false
        backgroundScope.launch {
            try {
                h.port.send("Hello again").collect { seen += it }
                closed = true
            } catch (failure: Exception) {
                ended = failure
            }
        }
        runCurrent()
        h.refuseLatest("prompt.submit", 4001, "session_busy", """{"reason":"session_busy"}""")
        settle()
        assertEquals(listOf(TypedChatUpdate.Failed("session_busy")), seen)
        assertNull("not an exception, which the screen reads as the Stop of an interrupted reply", ended)
        assertTrue(closed)
    }

    @Test
    fun `a stored chat that is gone for good fails a settings call, and opens no chat for it`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-gone"))
        val set = async { h.port.setReasoningEffort("high") }
        runCurrent()
        h.refuseLatest("config.set", 4001, "not_found", """{"reason":"not_found"}""")
        runCurrent()
        assertEquals("the stored chat is asked for once", "stored-1", h.params("session.resume").getValue("session_id").jsonPrimitive.content)
        h.refuseLatest("session.resume", 4001, "not_found", """{"reason":"not_found"}""")
        runCurrent()
        assertEquals(SettingResult.Refused, set.await())
        assertEquals("no chat is opened for a setting", 0, h.frames("session.create").size)
    }

    @Test
    fun `runtime_draining at launch is asked again, and leaves the record`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val restoring = backgroundScope.async { h.port.history() }
        runCurrent()
        h.refuseLatest("session.resume", 4001, "runtime_draining", """{"reason":"runtime_draining"}""")
        runCurrent()
        // a resume the server could not answer now is asked again after 2 s, 4 s and 8 s, as a prompt is (BL-10),
        // and nothing is forgotten meanwhile
        advanceTimeBy(2_000L - 1)
        runCurrent()
        assertEquals(1, h.frames("session.resume").size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, h.frames("session.resume").size)
        h.refuseLatest("session.resume", 4001, "runtime_draining", """{"reason":"runtime_draining"}""")
        runCurrent()
        advanceTimeBy(4_000L - 1)
        runCurrent()
        assertEquals(2, h.frames("session.resume").size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(3, h.frames("session.resume").size)
        h.refuseLatest("session.resume", 4001, "runtime_draining", """{"reason":"runtime_draining"}""")
        runCurrent()
        advanceTimeBy(8_000L - 1)
        runCurrent()
        assertEquals(3, h.frames("session.resume").size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(4, h.frames("session.resume").size)
        h.refuseLatest("session.resume", 4001, "runtime_draining", """{"reason":"runtime_draining"}""")
        runCurrent()

        // then the refusal stands: a failure in Hermes' words, and the chat is still the phone's (the server was not
        // ready, the chat is not gone)
        assertEquals(ChatOpen.Failed("runtime_draining"), restoring.await())
        assertEquals(SessionStore.OwnSession("stored-1", "rt-1"), h.sessions.own())
        // a refusal that stands from the start is the same: only a chat that is gone is forgotten
        val again = backgroundScope.async { h.port.history() }
        runCurrent()
        h.refuseLatest("session.resume", 4001, "invalid_params", """{"reason":"invalid_params"}""")
        runCurrent()
        assertEquals(ChatOpen.Failed("invalid_params"), again.await())
        assertEquals(SessionStore.OwnSession("stored-1", "rt-1"), h.sessions.own())
    }

    @Test
    fun `a chat that is gone is forgotten at launch, as before`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val restoring = backgroundScope.async { h.port.history() }
        runCurrent()
        h.refuseLatest("session.resume", 4001, "not_found", """{"reason":"not_found"}""")
        runCurrent()
        assertEquals(ChatOpen.Failed("not_found"), restoring.await())
        assertNull(h.sessions.own())
        assertNull(h.port.openStoredChat.value)
    }

    @Test
    fun `two bots - the resume and the second submit name the bot the chat is`() =
        wired(routing = BotRouting(active = { "dev" }, defaultName = { "karga" })) { h ->
            // the chat is the ops bot's; the bot on screen is another one
            val routing = requireNotNull(h.routing)
            routing.remember("rt-1", "ops")
            routing.remember("stored-1", "ops")
            val (controller, joined) = openChat(h)
            assertEquals("the launch's resumes name the chat's bot", List(joined) { "ops" }, h.frames("session.resume").map { it.getValue("params").jsonObject["profile"]?.jsonPrimitive?.content })
            refused(h, controller, 4001, "permission_denied", RESUME_REQUIRED)
            assertEquals("ops", h.params("prompt.submit")["profile"]?.jsonPrimitive?.content)

            h.answerLatest("session.resume", """{"session_id":"rt-2","stored_session_id":"stored-1"}""")
            settle()
            h.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
            settle()
            assertEquals(
                "the launch's and the resume: the chat's bot, not the one on screen",
                List(joined + 1) { "ops" },
                h.frames("session.resume").map { it.getValue("params").jsonObject["profile"]?.jsonPrimitive?.content },
            )
            assertEquals(
                "the first submit and the second: the same bot",
                listOf("ops", "ops"),
                h.frames("prompt.submit").map { it.getValue("params").jsonObject["profile"]?.jsonPrimitive?.content },
            )
            assertEquals("and the runtime id the resume gave is the ops bot's too", "ops", routing.botOf("rt-2"))
        }

    @Test
    fun `an approval refused because the socket is not attached is answered again once the chat is resumed, and a refusal that stays keeps its card`() =
        wired { h ->
            val (controller, joined) = openChat(h)
            h.transport.frame(start("rt-1", 20, "t20"))
            settle()
            h.answerLatest("session.resume", """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":1,"messages":[{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"},{"role":"user","text":"From the Mac"}],"running":true,"info":{},"inflight":{"user":"From the Mac","assistant":"","streaming":true}}""")
            settle()
            h.transport.frame(approvalAsked("srq-80", "apr-80"))
            settle()
            assertTrue(controller.state.value.busy)
            assertEquals("srq-80", controller.state.value.turns.last().approval?.requestId)

            controller.answerApproval(TurnApprovalAnswer.Once)
            settle()
            assertEquals(TurnApprovalAnswer.Once, controller.state.value.turns.last().approval?.answered)
            assertEquals("answered once, on the chat the request named", "rt-1", h.params("approval.respond").getValue("session_id").jsonPrimitive.content)
            // this socket is not attached to the chat: Hermes refuses the answer
            h.refuseLatest("approval.respond", 4001, "permission_denied", RESUME_REQUIRED)
            settle()

            // the chat is resumed once, and the answer goes again under the id the server gives it
            val resumes = h.frames("session.resume")
            assertEquals("the launch's, the turn's, and one more", joined + 2, resumes.size)
            assertEquals("rt-1", resumes.last().getValue("params").jsonObject.getValue("session_id").jsonPrimitive.content)
            assertEquals(true, resumes.last().getValue("params").jsonObject["omit_messages"]?.jsonPrimitive?.booleanOrNull)
            h.answerLatest("session.resume", """{"session_id":"rt-2","stored_session_id":"stored-1"}""")
            settle()
            val answers = h.frames("approval.respond")
            assertEquals(2, answers.size)
            assertEquals("the answer again, on the resumed chat", "rt-2", answers.last().getValue("params").jsonObject.getValue("session_id").jsonPrimitive.content)
            assertEquals("apr-80", answers.last().getValue("params").jsonObject.getValue("request_id").jsonPrimitive.content)
            // Hermes does not take it this time either: the card asks again, and is not taken down
            h.refuseLatest("approval.respond", 4001, "invalid_params", """{"reason":"invalid_params"}""")
            settle()
            val card = controller.state.value.turns.last().approval
            assertEquals("the card is still up, to be answered again", "srq-80", card?.requestId)
            assertNull("its answer was not taken", card?.answered)
            // so it can be answered again; and the chat is asked about no further
            controller.answerApproval(TurnApprovalAnswer.Once)
            settle()
            assertEquals(3, h.frames("approval.respond").size)
            assertEquals(joined + 2, h.frames("session.resume").size)
        }
}
