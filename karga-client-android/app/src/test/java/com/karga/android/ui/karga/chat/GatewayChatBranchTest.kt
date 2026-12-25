package com.karga.android.ui.karga.chat

import android.app.Application
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.BotRouting
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.GatewayClient
import com.karga.android.net.InMemoryMessageOutbox
import com.karga.android.net.InMemorySessionStore
import com.karga.android.net.InMemoryWatermarks
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.SessionStore
import com.karga.android.net.TestFrames
import com.karga.android.net.TransportStatus
import com.karga.android.ui.chat.ChatBranchResult
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatTurn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BL-21: Branch from here through the real port and client over a scripted socket (Hermes 1.0's session authority):
 * one `session.mutate` at the reply's row, under the bot's profile, with the fences the client learned; one retry on a
 * fence refusal, one after a resume; a lost answer replayed under the same key; two taps while one is under way are
 * one; nothing at all on the older wire. And the end of a reply names its row, for the phone's own turn and another's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GatewayChatBranchTest {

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
        val sessions = InMemorySessionStore()
        val port = GatewayChatPort(
            clients = MutableStateFlow(client),
            sessions = sessions,
            scope = scope.backgroundScope,
            outbox = InMemoryMessageOutbox(),
            server = { "192.0.2.10" },
        )

        /** BL-09: Hermes 1.0's first frame says the chats are behind a session authority, each counted in an epoch of its own. */
        var sessionAuthority = true

        private fun ready(epoch: String): String =
            TestFrames.gatewayReady(epoch).let { if (sessionAuthority) it.replace("\"heartbeat\": true", "\"heartbeat\": true, \"session_authority\": true") else it }

        fun start(epoch: String = "e2") {
            client.start()
            scope.runCurrent()
            transport.frame(ready(epoch))
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            scope.runCurrent()
            assertTrue("the socket is up", client.status.value is TransportStatus.Online)
        }

        fun frames(method: String): List<JsonObject> =
            transport.sent.filter { it.contains("\"$method\"") }.map { Json.parseToJsonElement(it).jsonObject }

        fun params(method: String): JsonObject = frames(method).last().getValue("params").jsonObject

        fun answerLatest(method: String, result: String) {
            transport.frame(TestFrames.respondTo(transport.sent.last { it.contains("\"$method\"") }, result))
        }

        fun refuseLatest(method: String, code: Int, message: String, dataJson: String? = null) {
            val id = Json.parseToJsonElement(transport.sent.last { it.contains("\"$method\"") }).jsonObject.getValue("id")
            val data = dataJson?.let { ""","data":$it""" } ?: ""
            transport.frame("""{"jsonrpc":"2.0","id":$id,"error":{"code":$code,"message":"$message"$data}}""")
        }

        /** The socket drops with a code the client retries. */
        fun drop() {
            transport.fail(java.io.IOException("socket reset"))
            scope.runCurrent()
        }

        /** The backoff runs out, the socket is up again, and the chat is re-attached: [rows] answers the re-attach's resume. */
        fun back(scope: TestScope, rows: String) = with(scope) {
            advanceTimeBy(2_000)
            runCurrent()
            transport.frame(ready("e3"))
            runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last { it.contains("\"client.capabilities\"") }, """{"server_requests":[]}"""))
            answerLatest("session.resume", rows)
            runCurrent()
            assertTrue(client.status.value is TransportStatus.Online)
        }
    }

    private fun wired(sessionAuthority: Boolean = true, routing: BotRouting? = null, body: suspend TestScope.(Harness) -> Unit) = runTest {
        val h = Harness(this, routing)
        h.sessionAuthority = sessionAuthority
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

    private val own = SessionStore.OwnSession(storedSessionId = "s-1", runtimeSessionId = "s-1")
    private val branched = """{"session_id":"s-1","operation":"branch","revision":3,"execution_generation":2,"branched_session_id":"child-1","copied_messages":4}"""

    @Test
    fun `the branch is one session mutate at the reply's row, fenced as the client knows the chat`() = wired { h ->
        h.sessions.save(own)
        h.client.updateSessionFence("s-1", revision = 2, executionGeneration = 1, authoritative = true)

        val branch = async { h.port.branchAt(41L, "key-1") }
        runCurrent()
        assertTrue("offered: the wire is an authority's", h.port.branchesAtRows())
        val write = h.params("session.mutate")
        assertEquals("s-1", write.getValue("session_id").jsonPrimitive.content)
        assertEquals("branch", write.getValue("operation").jsonPrimitive.content)
        assertEquals(41L, write.getValue("payload").jsonObject.getValue("through_message_id").jsonPrimitive.longOrNull)
        assertEquals(2L, write.getValue("expected_revision").jsonPrimitive.longOrNull)
        assertEquals(1L, write.getValue("expected_generation").jsonPrimitive.longOrNull)
        assertEquals("nothing else is asked of the chat", 1, h.frames("session.mutate").size)
        assertTrue("the fence is the client's; the chat is not read again", h.frames("session.resume").isEmpty())

        h.answerLatest("session.mutate", branched)
        assertEquals(ChatBranchResult.Created("child-1"), branch.await())
        assertEquals("the answer's fence is the client's now", GatewayClient.SessionFence(3, 2), h.client.sessionFence("s-1"))
    }

    @Test
    fun `a client that holds no fence for the chat yet reads it once, then writes`() = wired { h ->
        h.sessions.save(own)
        assertNull("nothing is learned of the chat yet", h.client.sessionFence("s-1"))

        val branch = async { h.port.branchAt(41L, "key-1") }
        runCurrent()
        val read = h.params("session.resume")
        assertEquals("s-1", read.getValue("session_id").jsonPrimitive.content)
        assertEquals("the chat without its rows", "true", read.getValue("omit_messages").jsonPrimitive.content)
        assertTrue("nothing is written before the read answers", h.frames("session.mutate").isEmpty())
        h.answerLatest("session.resume", """{"session_id":"s-1","stored_session_id":"s-1","revision":2,"execution_generation":1,"message_count":0,"messages":[],"info":{}}""")
        settle()
        val write = h.params("session.mutate")
        assertEquals(2L, write.getValue("expected_revision").jsonPrimitive.longOrNull)
        assertEquals(1L, write.getValue("expected_generation").jsonPrimitive.longOrNull)

        h.answerLatest("session.mutate", branched)
        assertEquals(ChatBranchResult.Created("child-1"), branch.await())
        assertEquals("read once", 1, h.frames("session.resume").size)
    }

    @Test
    fun `two taps while one is under way are one frame, answered alike`() = wired { h ->
        h.sessions.save(own)
        h.client.updateSessionFence("s-1", revision = 2, executionGeneration = 1, authoritative = true)

        val first = async { h.port.branchAt(41L, "key-1") }
        val second = async { h.port.branchAt(41L, "key-1") }
        runCurrent()
        assertEquals(1, h.frames("session.mutate").size)

        h.answerLatest("session.mutate", branched)
        assertEquals(ChatBranchResult.Created("child-1"), first.await())
        assertEquals(ChatBranchResult.Created("child-1"), second.await())
        assertEquals(1, h.frames("session.mutate").size)
    }

    @Test
    fun `a fence refusal is retried once with the fresh fences, and two end Rejected`() = wired { h ->
        h.sessions.save(own)
        h.client.updateSessionFence("s-1", revision = 2, executionGeneration = 1, authoritative = true)

        val branch = async { h.port.branchAt(41L, "key-1") }
        runCurrent()
        h.refuseLatest("session.mutate", 4001, "revision_conflict", """{"reason":"revision_conflict","revision":5,"execution_generation":3}""")
        settle()
        val again = h.params("session.mutate")
        assertEquals(5L, again.getValue("expected_revision").jsonPrimitive.longOrNull)
        assertEquals(3L, again.getValue("expected_generation").jsonPrimitive.longOrNull)
        assertNotEquals(h.frames("session.mutate")[0].getValue("params").jsonObject.getValue("request_id"), again.getValue("request_id"))
        h.refuseLatest("session.mutate", 4001, "revision_conflict", """{"reason":"revision_conflict","revision":6,"execution_generation":4}""")

        assertEquals(ChatBranchResult.Rejected, branch.await())
        assertEquals("one retry", 2, h.frames("session.mutate").size)
    }

    @Test
    fun `a chat the server does not hold under the phone's id is resumed once, and the branch asked again under the id it gives`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-stale"))
        h.client.updateSessionFence("rt-stale", revision = 1, executionGeneration = 1, authoritative = true)

        val branch = async { h.port.branchAt(41L, "key-1") }
        runCurrent()
        assertEquals("rt-stale", h.params("session.mutate").getValue("session_id").jsonPrimitive.content)
        h.refuseLatest("session.mutate", 4001, "not_found", """{"reason":"not_found"}""")
        settle()

        assertEquals("the stored chat, resumed once without its rows", "stored-1", h.params("session.resume").getValue("session_id").jsonPrimitive.content)
        assertEquals("true", h.params("session.resume").getValue("omit_messages").jsonPrimitive.content)
        h.answerLatest("session.resume", """{"session_id":"rt-fresh","stored_session_id":"stored-1","revision":2,"execution_generation":2,"message_count":0,"messages":[],"info":{}}""")
        settle()
        val again = h.params("session.mutate")
        assertEquals("rt-fresh", again.getValue("session_id").jsonPrimitive.content)
        assertEquals(2L, again.getValue("expected_revision").jsonPrimitive.longOrNull)
        assertEquals(2L, again.getValue("expected_generation").jsonPrimitive.longOrNull)
        assertEquals(41L, again.getValue("payload").jsonObject.getValue("through_message_id").jsonPrimitive.longOrNull)

        h.answerLatest("session.mutate", branched.replace("s-1", "rt-fresh"))
        assertEquals(ChatBranchResult.Created("child-1"), branch.await())
        assertEquals("rt-fresh", h.sessions.own()?.runtimeSessionId)
    }

    @Test
    fun `a lost answer is Unconfirmed, and the same key replays the same frame once the socket is back`() = wired { h ->
        h.sessions.save(own)
        h.client.updateSessionFence("s-1", revision = 2, executionGeneration = 1, authoritative = true)

        val first = async { h.port.branchAt(41L, "key-1") }
        runCurrent()
        val sent = h.frames("session.mutate").single().getValue("params").jsonObject
        h.drop()
        assertEquals(ChatBranchResult.Unconfirmed, first.await())

        h.back(this, """{"session_id":"s-1","stored_session_id":"s-1","revision":2,"execution_generation":1,"message_count":0,"messages":[],"info":{}}""")
        val second = async { h.port.branchAt(41L, "key-1") }
        runCurrent()
        assertEquals("replayed as it went", sent, h.params("session.mutate"))
        h.answerLatest("session.mutate", branched)
        assertEquals(ChatBranchResult.Created("child-1"), second.await())
    }

    @Test
    fun `a refusal that stands is Rejected, and one that says the write is not this gateway's is Unsupported`() = wired { h ->
        h.sessions.save(own)
        h.client.updateSessionFence("s-1", revision = 2, executionGeneration = 1, authoritative = true)

        val refused = async { h.port.branchAt(41L, "key-1") }
        runCurrent()
        h.refuseLatest("session.mutate", 4001, "invalid_params", """{"reason":"invalid_params"}""")
        assertEquals(ChatBranchResult.Rejected, refused.await())

        val unsupported = async { h.port.branchAt(42L, "key-2") }
        runCurrent()
        h.refuseLatest("session.mutate", 4001, "runtime_coordination_required", """{"reason":"runtime_coordination_required"}""")
        assertEquals(ChatBranchResult.Unsupported, unsupported.await())
        assertEquals(2, h.frames("session.mutate").size)
    }

    @Test
    fun `on the older wire nothing is offered, and nothing is sent`() = wired(sessionAuthority = false) { h ->
        h.sessions.save(own)
        assertEquals(false, h.port.branchesAtRows())
        assertEquals(ChatBranchResult.Unsupported, h.port.branchAt(41L, "key-1"))
        assertTrue(h.frames("session.mutate").isEmpty())
    }

    @Test
    fun `the frame carries the bot the chat is`() = wired(routing = BotRouting(active = { "dev" }, defaultName = { "karga" })) { h ->
        h.sessions.save(own)
        requireNotNull(h.routing).remember("s-1", "ops")
        h.client.updateSessionFence("s-1", revision = 2, executionGeneration = 1, authoritative = true)

        val branch = async { h.port.branchAt(41L, "key-1") }
        runCurrent()
        assertEquals("ops", h.params("session.mutate")["profile"]?.jsonPrimitive?.content)
        h.answerLatest("session.mutate", branched)
        assertEquals(ChatBranchResult.Created("child-1"), branch.await())
    }

    /** `session.resume`'s answer at a join, in Hermes' shape: the rows, nothing running. */
    private fun resumed(vararg rows: Pair<String, String>): String {
        val messages = rows.joinToString(",") { (role, text) -> """{"role":"$role","text":"$text"}""" }
        return """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":${rows.size},"messages":[$messages],"running":false,"info":{}}"""
    }

    private fun event(session: String, seq: Long, type: String, payload: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"$session","seq":$seq,"payload":$payload}}"""

    /** The stored chat opened as a launch opens it: resumed for its rows and followed. */
    private suspend fun TestScope.openChat(h: Harness): TypedChatController {
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        val rows = resumed("user" to "Hi", "assistant" to "Hello")
        for (id in 2..3) h.transport.frame(TestFrames.respondTo(h.transport.sent.first { Regex("\"id\":$id[,}]").containsMatchIn(it) }, rows))
        settle()
        return controller
    }

    @Test
    fun `the end of the phone's own reply names its row, when the server says it`() = wired { h ->
        val controller = openChat(h)
        controller.edit("count")
        controller.send()
        runCurrent()
        h.answerLatest("prompt.submit", """{"status":"streaming","admission":"started","user_row_id":5}""")
        settle()
        h.transport.frame(event("rt-1", 20, "message.start", """{"turn_id":"t20"}"""))
        h.transport.frame(event("rt-1", 21, "message.delta", """{"text":"One two three"}"""))
        h.transport.frame(event("rt-1", 22, "message.complete", """{"text":"One two three","status":"complete","persisted_turn":{"complete":true,"final_assistant_row_id":41,"user_row_id":5,"submission_id":"${controller.state.value.turns.last().sentAs}","row_ids":[5,41]}}"""))
        settle()
        val turn = controller.state.value.turns.last()
        assertEquals(TypedChatTurn.Status.Complete, turn.status)
        assertEquals(41L, turn.replyRow)
    }

    @Test
    fun `and leaves it without one when the server says nothing of it`() = wired { h ->
        val controller = openChat(h)
        controller.edit("count")
        controller.send()
        runCurrent()
        h.answerLatest("prompt.submit", """{"status":"streaming","admission":"started","user_row_id":5}""")
        settle()
        h.transport.frame(event("rt-1", 20, "message.start", """{"turn_id":"t20"}"""))
        h.transport.frame(event("rt-1", 22, "message.complete", """{"text":"One two three","status":"complete"}"""))
        settle()
        assertEquals(TypedChatTurn.Status.Complete, controller.state.value.turns.last().status)
        assertNull(controller.state.value.turns.last().replyRow)
    }

    @Test
    fun `the end of another device's reply names its row too`() = wired { h ->
        val controller = openChat(h)
        // another device's turn starts; the server is asked whose it is, and says
        h.transport.frame(event("rt-1", 30, "message.start", """{"turn_id":"t30"}"""))
        settle()
        assertEquals(3, h.frames("session.resume").size)
        h.transport.frame(
            TestFrames.respondTo(
                h.transport.sent.first { Regex("\"id\":4[,}]").containsMatchIn(it) },
                """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":2,"messages":[{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"}],"running":true,"info":{},"inflight":{"user":"from the Mac","assistant":"","streaming":true}}""",
            ),
        )
        settle()
        assertEquals("from the Mac", controller.state.value.turns.last().prompt)
        h.transport.frame(event("rt-1", 31, "message.delta", """{"text":"Working"}"""))
        h.transport.frame(event("rt-1", 32, "message.complete", """{"text":"Working","status":"complete","persisted_turn":{"complete":true,"final_assistant_row_id":52,"row_ids":[50,52]}}"""))
        settle()
        val foreign = controller.state.value.turns.last()
        assertEquals(TypedChatTurn.Status.Complete, foreign.status)
        assertEquals("Working", foreign.reply)
        // its rows, read at its end, say the same
        h.answerLatest("session.resume", """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":4,"messages":[{"role":"user","text":"Hi","row_id":2},{"role":"assistant","text":"Hello","row_id":3},{"role":"user","text":"from the Mac","row_id":50},{"role":"assistant","text":"Working","row_id":52}],"running":false,"info":{}}""")
        settle()
        assertEquals(52L, controller.state.value.turns.last().replyRow)
    }
}
