package com.karga.android.ui.karga.chat

import android.app.Application
import com.karga.android.net.BackoffPolicy
import com.karga.android.net.ConnectionConfig
import com.karga.android.net.GatewayClient
import com.karga.android.net.InMemorySessionStore
import com.karga.android.net.InMemoryWatermarks
import com.karga.android.net.ScriptedTransport
import com.karga.android.net.SessionStore
import com.karga.android.net.TestFrames
import com.karga.android.ui.chat.TurnApproval
import com.karga.android.ui.chat.TurnApprovalAnswer
import com.karga.android.ui.chat.TypedChatUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * An approval asked during a turn this phone did not start is answered here through Hermes' `approval.respond`
 * (M2.0, A2), with the approval's own id, and the card follows what the server says: withdrawn when the request was
 * settled elsewhere, open again when Hermes did not take the answer.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GatewayChatAnswerTest {

/** The chat port over a scripted socket: the test answers every request exactly once. */
    private class Harness(val scope: TestScope) {
        val transport = ScriptedTransport()
        val client = GatewayClient(
            transport = transport,
            watermarks = InMemoryWatermarks(),
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
        )
        val sessions = InMemorySessionStore()
        val port = GatewayChatPort(MutableStateFlow(client), sessions, scope = scope.backgroundScope)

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

        /** Answers the newest frame of [method], as the server would, once. */
        fun answerLatest(method: String, result: String) {
            val wire = transport.sent.last { it.contains("\"$method\"") }
            transport.frame(TestFrames.respondTo(wire, result))
        }
    }

    private fun wired(body: suspend TestScope.(Harness) -> Unit) = runTest {
        // the port answers in its own scope on the main dispatcher: here that is the test's
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val h = Harness(this)
        h.start()
        try {
            body(h)
        } finally {
            h.client.stop()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    /** Lets a frame run its course: the socket's reader, the port, the collector (each a pass on the scheduler). */
    private fun TestScope.settle() = repeat(4) { runCurrent() }

    private fun start(session: String, seq: Long, turn: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"$session","seq":$seq,"payload":{"turn_id":"$turn"}}}"""

    private fun resumed(running: Boolean, vararg rows: Pair<String, String>, inflightUser: String? = null): String {
        val messages = rows.joinToString(",") { (role, text) -> """{"role":"$role","text":"$text"}""" }
        val inflight = if (running) ""","inflight":{"user":"$inflightUser","assistant":"","streaming":true}""" else ""
        return """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":${rows.size},"messages":[$messages],"running":$running,"info":{}$inflight}"""
    }

    /** An approval Hermes asks for, in the captured shape (contract fixture), on the open chat's session. */
    private fun approvalAsked(srq: String, approvalId: String) =
        "{\"jsonrpc\":\"2.0\",\"id\":\"$srq\",\"method\":\"approval\",\"params\":{" +
            "\"session_id\":\"rt-1\",\"request_id\":\"$approvalId\",\"command\":\"rm -rf build\"," +
            "\"description\":\"Deletes the build folder\",\"choices\":[\"once\",\"session\",\"always\",\"deny\"]," +
            "\"tool_name\":\"bash\",\"allow_session\":true,\"allow_permanent\":false}}"

    private fun cancelOf(srq: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"request.cancel","session_id":"rt-1","payload":{"id":"$srq","method":"approval","reason":"resolved"}}}"""

    @Test
    fun `an approval during another device's turn is answered with the approval's own id, and the card follows the server`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val watched = mutableListOf<TypedChatUpdate>()
        backgroundScope.launch { h.port.watch().collect { watched += it } }
        settle()
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        settle()
        h.transport.frame(start("rt-1", 40, "t7"))
        settle()
        h.answerLatest("session.resume", resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"))
        settle()

        val wire = approvalAsked("srq-40", "apr-40")
        h.transport.frame(wire)
        settle()
        assertEquals(TypedChatUpdate.ApprovalAsked(TurnApproval("srq-40", "rm -rf build", "Deletes the build folder", allowSession = true, allowAlways = false)), watched.last())
        assertTrue(h.port.answer("srq-40", TurnApprovalAnswer.Once))
        settle()
        val sent = h.frames("approval.respond").single().getValue("params").jsonObject
        assertEquals("rt-1", sent.getValue("session_id").jsonPrimitive.content)
        assertEquals("the approval's own id, not the request frame's", "apr-40", sent.getValue("request_id").jsonPrimitive.content)
        assertEquals("once", sent.getValue("choice").jsonPrimitive.content)
        assertEquals("a second tap has nothing to answer", false, h.port.answer("srq-40", TurnApprovalAnswer.Once))

        // settled elsewhere: the card goes, as any withdrawn request does
        h.answerLatest("approval.respond", """{"resolved":0}""")
        settle()
        assertEquals(TypedChatUpdate.Withdrawn("srq-40"), watched.last())

        // taken: the card keeps its answer until the turn ends, as with the answer frame; Hermes' own withdrawal of
        // the request closes it on the devices that did not answer
        h.transport.frame(approvalAsked("srq-41", "apr-41"))
        settle()
        assertTrue(h.port.answer("srq-41", TurnApprovalAnswer.Always))
        settle()
        h.answerLatest("approval.respond", """{"resolved":1}""")
        settle()
        h.transport.frame(cancelOf("srq-41"))
        settle()
        assertEquals(
            TypedChatUpdate.ApprovalAsked(TurnApproval("srq-41", "rm -rf build", "Deletes the build folder", allowSession = true, allowAlways = false)),
            watched.last(),
        )
        assertEquals("a request Hermes withdrew takes no answer", false, h.port.answer("srq-41", TurnApprovalAnswer.Always))

        // refused: the card is open again
        h.transport.frame(approvalAsked("srq-42", "apr-42"))
        settle()
        assertTrue(h.port.answer("srq-42", TurnApprovalAnswer.Deny))
        settle()
        h.transport.frame(TestFrames.respondErrorTo(h.transport.sent.last { it.contains("\"approval.respond\"") }, 5004, "approval tool failed"))
        settle()
        assertEquals(TypedChatUpdate.AnswerRefused("srq-42"), watched.last())
        assertTrue(h.port.answer("srq-42", TurnApprovalAnswer.Deny))
    }

    /** The review's nit: an answer that could not leave the phone was taken, the card showed it, and reopened silently. It is not taken. */
    @Test
    fun `an answer that cannot leave the phone is not taken`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val watched = mutableListOf<TypedChatUpdate>()
        backgroundScope.launch { h.port.watch().collect { watched += it } }
        settle()
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        settle()
        h.transport.frame(start("rt-1", 40, "t7"))
        settle()
        h.answerLatest("session.resume", resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"))
        settle()
        h.transport.frame(approvalAsked("srq-50", "apr-50"))
        settle()
        assertEquals(TypedChatUpdate.ApprovalAsked(TurnApproval("srq-50", "rm -rf build", "Deletes the build folder", allowSession = true, allowAlways = false)), watched.last())

        // the socket drops; the phone is not connected when the card is answered
        h.transport.close(1000, "gone")
        settle()
        assertFalse(h.port.answer("srq-50", TurnApprovalAnswer.Once))
        assertEquals("nothing is sent", 0, h.frames("approval.respond").size)
        assertEquals("and the card hears nothing: it stays as it was", TypedChatUpdate.ApprovalAsked(TurnApproval("srq-50", "rm -rf build", "Deletes the build folder", allowSession = true, allowAlways = false)), watched.last())
    }
}
