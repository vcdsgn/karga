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
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatTurn
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BL-06: an answer is decoded off the chat's thread, and between its arrival and the end of its decode the chat goes on
 * streaming. A piece that streams in that window is not in the rows the answer carries: routed to the screen and then
 * replaced by them, it was lost, and the stream, placed again from the rows' end, no longer took the rest of the reply.
 * The window is held open here by a compute context that runs nothing until the test lets it: on a join, back in the
 * app, on a re-attach, and after another device's turn, the reply on screen is whole with nothing twice; and a request
 * the server withdraws in the window is not put back as open by the answer's list.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GatewayChatDecodeWindowTest {

    /** A stand-in for the compute context: what it is given waits until [letGo], so the test says when a decode ends. */
    private class HeldBack(scheduler: TestCoroutineScheduler) : CoroutineDispatcher() {
        private val test = StandardTestDispatcher(scheduler)
        private val kept = ArrayDeque<Pair<CoroutineContext, Runnable>>()
        val waiting: Int get() = kept.size

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = true

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            kept.addLast(context to block)
        }

        /** Hands what was kept to the test's scheduler, which runs it in its next pass. */
        fun letGo() {
            while (kept.isNotEmpty()) {
                val (context, block) = kept.removeFirst()
                test.dispatch(context, block)
            }
        }
    }

    /** The chat port and its client over a scripted socket, both decoding on [compute]. */
    private class Harness(val scope: TestScope) {
        val compute = HeldBack(scope.testScheduler)
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        val client = GatewayClient(
            transport = transport,
            watermarks = watermarks,
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
            compute = compute,
        )
        /** What the runtime publishes: the client of the moment. */
        val clients = MutableStateFlow<GatewayClient?>(client)
        /** The socket of the client built in the first one's place, once there is one. */
        var laterTransport: ScriptedTransport? = null
        val sessions = InMemorySessionStore()
        /** karga #29: the app back in the foreground, as MainActivity.onStart says it through the runtime. */
        val returns = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val port = GatewayChatPort(clients, sessions, scope = scope.backgroundScope, returns = returns, compute = compute)

        fun start() {
            client.start()
            scope.runCurrent()
            transport.frame(TestFrames.gatewayReady("e2"))
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            scope.runCurrent()
            assertTrue("the socket is up", client.status.value is com.karga.android.net.TransportStatus.Online)
        }

        /** How many `session.resume` the first socket carried. */
        fun resumes(): Int = transport.sent.count { it.contains("\"session.resume\"") }

        /**
         * What the runtime does on a return to the app after the socket dropped (ClientRuntime, ConnectionOwner): the
         * client is retired and stopped, a new one is built on a new socket with the same watermarks, started and
         * published. Online here.
         */
        fun replaced(): ScriptedTransport {
            client.stop()
            scope.runCurrent()
            val wire = ScriptedTransport()
            val built = GatewayClient(
                transport = wire,
                watermarks = watermarks,
                config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
                scope = scope,
                backoff = BackoffPolicy(jitterRatio = 0.0),
                compute = compute,
            )
            laterTransport = wire
            built.start()
            clients.value = built
            scope.runCurrent()
            wire.frame(TestFrames.gatewayReady("e2"))
            scope.runCurrent()
            // the replay request goes out beside the capabilities one: the capabilities are answered by name
            wire.frame(TestFrames.respondTo(wire.sent.last { it.contains("\"client.capabilities\"") }, """{"server_requests":[]}"""))
            scope.runCurrent()
            return wire
        }
    }

    private fun wired(body: suspend TestScope.(Harness) -> Unit) = runTest {
        val h = Harness(this)
        h.start()
        try {
            body(h)
        } finally {
            // a decode still held would keep its caller from ending once stopped, and the run with it
            decode(h)
            h.client.stop()
            h.clients.value?.takeIf { it !== h.client }?.stop()
            runCurrent()
        }
    }

    /** Answers the request the socket carried under this id, as the server would, once. */
    private fun answer(wire: ScriptedTransport, id: Int, result: String) {
        val request = wire.sent.first { Regex("\"id\":$id[,}]").containsMatchIn(it) }
        wire.frame(TestFrames.respondTo(request, result))
    }

    /** Answers the newest frame of [method] on this socket, as the server would, once. */
    private fun answerNewest(wire: ScriptedTransport, method: String, result: String) {
        wire.frame(TestFrames.respondTo(wire.sent.last { it.contains("\"$method\"") }, result))
    }

    /** Lets a frame run its course: the socket's reader, the port, the collector (each a pass on the scheduler). */
    private fun TestScope.settle() = repeat(4) { runCurrent() }

    /** Lets the answer be read, then ends every decode that waits and lets its caller go on, as long as any waits: the rows the port maps are a decode of their own. */
    private fun TestScope.decode(h: Harness) {
        runCurrent()
        while (h.compute.waiting > 0) {
            h.compute.letGo()
            runCurrent()
        }
    }

    private fun start(session: String, seq: Long, turn: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"$session","seq":$seq,"payload":{"turn_id":"$turn"}}}"""

    /** A piece of the reply, stamped as the server stamps it: the segment and the offset in it (UTF-16 units). */
    private fun delta(session: String, seq: Long, turn: String, offset: Int, text: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"$session","seq":$seq,""" +
            """"payload":{"offset":$offset,"segment":0,"text":"$text","turn_id":"$turn"}}}"""

    private fun complete(session: String, seq: Long) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"$session","seq":$seq,""" +
            """"payload":{"text":"done","status":"complete"}}}"""

    /** `session.resume`'s answer, in Hermes' shape: the rows, and the turn that runs with its text so far. */
    private fun resumed(
        running: Boolean,
        vararg rows: Pair<String, String>,
        inflightUser: String? = null,
        inflightAssistant: String = "",
    ): String {
        val messages = rows.joinToString(",") { (role, text) -> """{"role":"$role","text":"$text"}""" }
        val inflight = if (running) {
            ""","inflight":{"user":${if (inflightUser == null) "null" else "\"$inflightUser\""},"assistant":"$inflightAssistant","streaming":true}"""
        } else ""
        return """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":${rows.size},"messages":[$messages],""" +
            """"running":$running,"info":{}$inflight}"""
    }

    /** The same without the transcript, as a return to the app and a re-attach ask first. */
    private fun deferred(running: Boolean, inflightUser: String, inflightAssistant: String) =
        """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":0,"messages":[],"hydrating":false,""" +
            """"running":$running,"info":{},"inflight":{"user":"$inflightUser","assistant":"$inflightAssistant","streaming":true}}"""

    /** An approval Hermes asks for, in the captured shape (contract fixture), on the open chat's session. */
    private fun approvalAsked(srq: String, approvalId: String) =
        "{\"jsonrpc\":\"2.0\",\"id\":\"$srq\",\"method\":\"approval\",\"params\":{" +
            "\"session_id\":\"rt-1\",\"request_id\":\"$approvalId\",\"command\":\"rm -rf build\"," +
            "\"description\":\"Deletes the build folder\",\"choices\":[\"once\",\"session\",\"always\",\"deny\"]," +
            "\"tool_name\":\"bash\",\"allow_session\":true,\"allow_permanent\":false}}"

    /** The same request among the answer's `open_requests`, as the server lists what it waits on. */
    private fun openIn(answer: String, srq: String, approvalId: String): String {
        val params = approvalAsked(srq, approvalId).substringAfter("\"params\":").removeSuffix("}")
        return answer.removeSuffix("}") + ""","open_requests":[{"id":"$srq","method":"approval","params":$params}]}"""
    }

    private fun cancelOf(srq: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"request.cancel","session_id":"rt-1","payload":{"id":"$srq","method":"approval","reason":"resolved"}}}"""

    private val idle = resumed(running = false, "user" to "Hi", "assistant" to "Hello")

    /**
     * The chat opened cold, as the screen does it. The follower's join is the first resume the socket carries (id 2):
     * the screen collects the chat's events from its start. It asks about the chat without its rows (BL-09); the rows
     * the screen loads are asked for beside it (id 3) and answered idle here. The join's answer is the test's to give:
     * with nothing on screen that runs, a turn it finds is read once more (id 4).
     */
    private suspend fun TestScope.opened(h: Harness, controller: TypedChatController) {
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        controller.loadHistory()
        settle()
        assertEquals("the join and the rows are asked for", 2, h.resumes())
        answer(h.transport, 3, idle)
        decode(h)
        settle()
        assertEquals(listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete)), controller.state.value.turns)
    }

    /** The join's small answer (id 2) says a turn another device runs: the rows are read once for it (id 4), and the test answers that. */
    private suspend fun TestScope.joinFindsATurn(h: Harness, inflightAssistant: String) {
        answer(h.transport, 2, deferred(running = true, inflightUser = "From the Mac", inflightAssistant = inflightAssistant))
        decode(h)
        settle()
        assertEquals("the rows are read once for the turn", 3, h.resumes())
    }

    private val joinedRows = resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac", inflightAssistant = "Look")

    /** The chat opened cold, then joined with a turn another device runs, its rows holding "Look": the screen shows it from its rows. */
    private suspend fun TestScope.joinedOnATurn(h: Harness, controller: TypedChatController) {
        opened(h, controller)
        joinFindsATurn(h, inflightAssistant = "Look")
        answer(h.transport, 4, joinedRows)
        decode(h)
        settle()
        assertEquals(TypedChatTurn("From the Mac", "Look", TypedChatTurn.Status.Sending, turnId = "joined"), controller.state.value.turns.last())
    }

    /** The prompt and the reply of the turn on screen. */
    private fun shown(controller: TypedChatController) = controller.state.value.turns.last().let { it.prompt to it.reply }

    @Test
    fun `a piece that streams while a join's answer is decoded follows the rows, once`() = wired { h ->
        val controller = TypedChatController(h.port, backgroundScope)
        opened(h, controller)
        // the join finds a turn another device runs, its rows holding "Hel": read once for it
        joinFindsATurn(h, inflightAssistant = "Hel")
        answer(h.transport, 4, joinedRows.replace("\"Look\"", "\"Hel\""))
        runCurrent()
        assertTrue("the answer is in and its rows are not decoded yet", h.compute.waiting > 0)
        // what streams meanwhile came after the answer: it is in no row
        h.transport.frame(delta("rt-1", 10, "t9", 3, "lo"))
        h.transport.frame(delta("rt-1", 11, "t9", 5, " world"))
        settle()
        decode(h)
        settle()
        assertEquals(TypedChatTurn("From the Mac", "Hello world", TypedChatTurn.Status.Sending, turnId = "joined"), controller.state.value.turns.last())
        // and the reply goes on from where the pieces left it
        h.transport.frame(delta("rt-1", 12, "t9", 11, "!"))
        settle()
        assertEquals("From the Mac" to "Hello world!", shown(controller))
        assertEquals("nothing is drawn twice", listOf("Hi", "From the Mac"), controller.state.value.turns.map { it.prompt })
    }

    @Test
    fun `a piece that streams while the rows are read on a return to the app follows them, once`() = wired { h ->
        val controller = TypedChatController(h.port, backgroundScope)
        joinedOnATurn(h, controller)

        // back in the app, past the port's throttle: the server runs a turn the screen never saw start, so the
        // transcript is read for it (the first ask is small, the second carries the rows)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        h.returns.emit(Unit)
        runCurrent()
        assertEquals(4, h.resumes())
        answer(h.transport, 5, deferred(running = true, inflightUser = "Second", inflightAssistant = "Hel"))
        runCurrent()
        decode(h)
        settle()
        assertEquals("the transcript is read", 5, h.resumes())
        answer(
            h.transport, 6,
            resumed(
                running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", "assistant" to "Look",
                "user" to "Second", inflightUser = "Second", inflightAssistant = "Hel",
            ),
        )
        runCurrent()
        assertTrue("the answer is in and its rows are not decoded yet", h.compute.waiting > 0)
        h.transport.frame(delta("rt-1", 20, "t2", 3, "lo"))
        h.transport.frame(delta("rt-1", 21, "t2", 5, " world"))
        settle()
        decode(h)
        settle()
        assertEquals(
            listOf(
                TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete),
                TypedChatTurn("From the Mac", "Look", TypedChatTurn.Status.Complete),
                TypedChatTurn("Second", "Hello world", TypedChatTurn.Status.Sending, turnId = "joined"),
            ),
            controller.state.value.turns,
        )
        h.transport.frame(delta("rt-1", 22, "t2", 11, "!"))
        settle()
        assertEquals("Second" to "Hello world!", shown(controller))
    }

    @Test
    fun `a piece that streams while a re-attach's answer is decoded follows the rows, once`() = wired { h ->
        val controller = TypedChatController(h.port, backgroundScope)
        joinedOnATurn(h, controller)

        // the socket dropped with the chat kept to seq 10; the app was away a while, and its return built a new client
        h.watermarks.setSeq("rt-1", 10)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        val wire = h.replaced()
        // the replay was cut (karga #23): its own decode let run, the transcript is read for the re-attach
        answerNewest(wire, "session.events.since", TestFrames.eventsSinceResult("e2", latestSeq = 10, truncated = true))
        decode(h)
        settle()
        assertEquals("the chat is re-attached from its transcript", 1, wire.sent.count { it.contains("\"session.resume\"") })
        answerNewest(
            wire, "session.resume",
            resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac", inflightAssistant = "Look"),
        )
        runCurrent()
        assertTrue("the answer is in and its rows are not decoded yet", h.compute.waiting > 0)
        wire.frame(delta("rt-1", 20, "t9", 4, "ing"))
        wire.frame(delta("rt-1", 21, "t9", 7, " there"))
        settle()
        decode(h)
        settle()
        assertEquals("From the Mac" to "Looking there", shown(controller))
        wire.frame(delta("rt-1", 22, "t9", 13, "."))
        settle()
        assertEquals("From the Mac" to "Looking there.", shown(controller))
        assertEquals("nothing is drawn twice", listOf("Hi", "From the Mac"), controller.state.value.turns.map { it.prompt })
    }

    @Test
    fun `a piece that streams while the rows are read after another device's turn follows the turn after it, once`() = wired { h ->
        val controller = TypedChatController(h.port, backgroundScope)
        joinedOnATurn(h, controller)

        // the turn ends, and another device starts the next one at once: the rows of the first are asked for (4), under
        // a hold that lets the start through at once, and the new turn is asked about beside it (5)
        h.transport.frame(complete("rt-1", 10))
        h.transport.frame(start("rt-1", 11, "t11"))
        settle()
        assertEquals(5, h.resumes())
        val runs = resumed(
            running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", "assistant" to "Look",
            "user" to "Next", inflightUser = "Next", inflightAssistant = "Hel",
        )
        answer(h.transport, 5, runs)
        answer(h.transport, 6, runs)
        runCurrent()
        assertTrue("the answers are in and their rows are not decoded yet", h.compute.waiting > 0)
        h.transport.frame(delta("rt-1", 12, "t11", 3, "lo"))
        h.transport.frame(delta("rt-1", 13, "t11", 5, " world"))
        settle()
        decode(h)
        settle()
        assertEquals(TypedChatTurn("Next", "Hello world", TypedChatTurn.Status.Sending, turnId = "t11"), controller.state.value.turns.last())
        h.transport.frame(delta("rt-1", 14, "t11", 11, "!"))
        settle()
        assertEquals("Next" to "Hello world!", shown(controller))
        assertEquals("nothing is drawn twice", listOf("Hi", "From the Mac", "Next"), controller.state.value.turns.map { it.prompt })
    }

    @Test
    fun `a request withdrawn while a join's answer is decoded is not put back as open by the answer's list`() = wired { h ->
        val controller = TypedChatController(h.port, backgroundScope)
        opened(h, controller)
        // the join's answer lists a request as open; the server withdraws it before the answer is decoded
        answer(h.transport, 2, openIn(deferred(running = true, inflightUser = "From the Mac", inflightAssistant = "Look"), "srq-71", "apr-71"))
        runCurrent()
        assertTrue("the answer is in and it is not decoded yet", h.compute.waiting > 0)
        h.transport.frame(cancelOf("srq-71"))
        settle()
        decode(h)
        settle()
        // the turn is read once for (BL-09), and the rows, newer than the withdrawal, no longer list the request
        assertEquals(3, h.resumes())
        answer(h.transport, 4, joinedRows)
        decode(h)
        settle()
        assertEquals("the turn is on screen from the rows it was read for", "From the Mac" to "Look", shown(controller))
        assertEquals("joined", controller.state.value.turns.last().turnId)
        assertTrue("no open request is left: ${h.client.openPrompts()}", h.client.openPrompts().isEmpty())
        assertNull("and no card stays up", controller.state.value.turns.last().approval)
    }
}
