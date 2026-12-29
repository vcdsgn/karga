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
import com.karga.android.ui.chat.ChatOpen
import com.karga.android.ui.chat.ChatResync
import com.karga.android.ui.chat.SettingResult
import com.karga.android.ui.chat.ToolDetail
import com.karga.android.ui.chat.TypedChatController
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.karga.android.ui.chat.TurnApproval
import com.karga.android.ui.chat.TurnApprovalAnswer
import com.karga.android.ui.chat.TurnMark
import com.karga.android.ui.chat.TurnQuestion
import com.karga.android.ui.chat.TurnReasoning
import com.karga.android.ui.chat.TurnReasoningCopy
import java.io.IOException
import kotlinx.serialization.json.jsonPrimitive

/** Answers the newest frame of [method] on this socket, as the server would, once. */
private fun ScriptedTransport.answerLatest(method: String, result: String) {
    val request = sent.last { it.contains("\"$method\"") }
    frame(TestFrames.respondTo(request, result))
}

/**
 * Turns of the open chat that this phone did not start, through the real client over a scripted socket (M2.0): a turn
 * the phone joins is shown from the server's rows and followed from there; one another device starts later is shown
 * when it starts, with the phone's own queued prompt kept out of it; the phone's own turn, acknowledged as streaming,
 * is never asked about. The pieces of another device's reply are placed by the server's stamps (segment, offset), the
 * way Hermes emits them (`tui_gateway/stream_segments.py`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GatewayChatWatchTest {

    /** A dispatcher that keeps what it is given until [run]: the port's compute, held back. */
    private class HeldCompute : CoroutineDispatcher() {
        private val kept = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            kept += block
        }

        fun run() {
            while (kept.isNotEmpty()) kept.removeFirst().run()
        }
    }

    /** The chat port over a scripted socket: the test answers every request exactly once. */
    private class Harness(val scope: TestScope, compute: CoroutineContext = EmptyCoroutineContext) {
        val transport = ScriptedTransport()
        val watermarks = InMemoryWatermarks()
        val client = GatewayClient(
            transport = transport,
            watermarks = watermarks,
            config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
            scope = scope,
            backoff = BackoffPolicy(jitterRatio = 0.0),
        )
        /** What the runtime publishes: the client of the moment. */
        val clients = MutableStateFlow<GatewayClient?>(client)
        /** The socket of the client built in the first one's place, once there is one. */
        var laterTransport: ScriptedTransport? = null

        /** The client published now: the first, or the one built in its place by the last [replaced]. */
        private var current: GatewayClient = client
        val sessions = InMemorySessionStore()
        /** karga #29: the app back in the foreground, as MainActivity.onStart says it through the runtime. */
        val returns = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val port = GatewayChatPort(clients, sessions, scope = scope.backgroundScope, returns = returns, compute = compute)

        /** BL-09: Hermes 1.0's first frame says the chats are behind a session authority, each counted in an epoch of its own. */
        var sessionAuthority = false

        private fun ready() =
            TestFrames.gatewayReady("e2").let { if (sessionAuthority) it.replace("\"heartbeat\": true", "\"heartbeat\": true, \"session_authority\": true") else it }

        fun start() {
            client.start()
            scope.runCurrent()
            transport.frame(ready())
            scope.runCurrent()
            transport.frame(TestFrames.respondTo(transport.sent.last(), """{"server_requests":[]}"""))
            scope.runCurrent()
            assertTrue("the socket is up", client.status.value is com.karga.android.net.TransportStatus.Online)
        }

        fun frames(method: String): List<JsonObject> =
            transport.sent.filter { it.contains("\"$method\"") }.map { Json.parseToJsonElement(it).jsonObject }

        /** Answers the newest frame of [method], as the server would, once. */
        fun answerLatest(method: String, result: String) = transport.answerLatest(method, result)

        /**
         * What the runtime does on a return to the app (ClientRuntime, ConnectionOwner): the client is retired and
         * stopped, a new one is built on a new socket with the same watermarks, started and published. Online here.
         */
        fun replaced(): ScriptedTransport {
            current.stop()
            scope.runCurrent()
            val wire = ScriptedTransport()
            val built = GatewayClient(
                transport = wire,
                watermarks = watermarks,
                config = ConnectionConfig(host = "test", port = 1, heartbeatIntervalMs = 0),
                scope = scope,
                backoff = BackoffPolicy(jitterRatio = 0.0),
            )
            laterTransport = wire
            current = built
            built.start()
            clients.value = built
            scope.runCurrent()
            wire.frame(ready())
            scope.runCurrent()
            // the replay request goes out beside the capabilities one: the capabilities are answered by name
            wire.answerLatest("client.capabilities", """{"server_requests":[]}""")
            scope.runCurrent()
            return wire
        }
    }

    /** The chat port over the scripted socket, online before [body]: as Hermes 1.0 answers when [authority] is set. */
    private fun wired(authority: Boolean = false, body: suspend TestScope.(Harness) -> Unit) = runTest {
        val h = Harness(this)
        h.sessionAuthority = authority
        h.start()
        try {
            body(h)
        } finally {
            h.client.stop()
            h.clients.value?.takeIf { it !== h.client }?.stop()
            runCurrent()
        }
    }

    private fun start(session: String, seq: Long, turn: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"$session","seq":$seq,"payload":{"turn_id":"$turn"}}}"""

    /** A piece of the reply, stamped as the server stamps it: the turn, the segment, the offset in it (UTF-16 units). */
    private fun delta(session: String, seq: Long, turn: String, offset: Int, text: String, segment: Int = 0) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"$session","seq":$seq,""" +
            """"payload":{"offset":$offset,"segment":$segment,"text":"$text","turn_id":"$turn"}}}"""

    /** A commentary beside tool calls, sealed: the segment closes and the next piece starts at offset 0 of the next one. */
    private fun interim(session: String, seq: Long, turn: String, segment: Int, text: String, alreadyStreamed: Boolean = true) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.interim","session_id":"$session","seq":$seq,""" +
            """"payload":{"text":"$text","already_streamed":$alreadyStreamed,"turn_id":"$turn","segment":$segment}}}"""

    /** The reply's end, in Hermes' shape since the turn status names exist (`complete`, `error`, `interrupted`). */
    private fun complete(session: String, seq: Long) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"$session","seq":$seq,"payload":{"text":"done","status":"complete"}}}"""

    /** `session.resume`'s answer, in Hermes' shape: the rows, and the turn that runs with its text so far. */
    private fun resumed(
        running: Boolean,
        vararg rows: Pair<String, String>,
        inflightUser: String? = null,
        inflightAssistant: String = "",
        queued: String? = null,
    ): String {
        val messages = rows.joinToString(",") { (role, text) -> """{"role":"$role","text":"$text"}""" }
        val inflight = if (running) {
            ""","inflight":{"user":${if (inflightUser == null) "null" else "\"$inflightUser\""},"assistant":"$inflightAssistant","streaming":true}"""
        } else ""
        val queue = queued?.let { ""","queued":{"user":"$it"}""" } ?: ""
        return """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":${rows.size},"messages":[$messages],""" +
            """"running":$running,"info":{}$inflight$queue}"""
    }

    /** Lets an event frame run its course: the socket's reader, the port, the collector (each a pass on the scheduler). */
    private fun TestScope.settle() = repeat(4) { runCurrent() }

    private fun TestScope.following(h: Harness): Pair<MutableList<TypedChatUpdate>, MutableList<ChatResync>> {
        val watched = mutableListOf<TypedChatUpdate>()
        val resyncs = mutableListOf<ChatResync>()
        backgroundScope.launch { h.port.watch().collect { watched += it } }
        backgroundScope.launch { h.port.resyncs.collect { resyncs += it } }
        runCurrent()
        return watched to resyncs
    }

    /**
     * karga #29: the app returns to the foreground with the socket it had (K53 keeps it warm for three minutes, and a
     * live turn holds it), a while after anything else asked about the chat: past the port's re-attach throttle.
     */
    private suspend fun TestScope.returning(h: Harness) {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        h.returns.emit(Unit)
        runCurrent()
    }

    /**
     * Whether a `session.resume` the phone sent leaves the transcript out: `defer_history`, and `omit_messages` beside it,
     * which alone Hermes 1.0 honours (BL-09).
     */
    private fun leavesTranscriptOut(frame: JsonObject): Boolean {
        val params = frame["params"]?.jsonObject ?: return false
        fun flag(name: String) = params[name]?.jsonPrimitive?.booleanOrNull == true
        return flag("defer_history") && flag("omit_messages")
    }

    private fun leavesTranscriptOut(wire: String): Boolean = leavesTranscriptOut(Json.parseToJsonElement(wire).jsonObject)

    /** Whether a `session.resume` the phone sent asks for the whole transcript. */
    private fun asksForTranscript(frame: JsonObject): Boolean = !leavesTranscriptOut(frame)

    @Test
    fun `joining a chat whose turn runs shows it from the server's rows and follows it`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, resyncs) = following(h)
        assertEquals("the chat is asked about to see what runs there", 1, h.frames("session.resume").size)
        assertTrue("without its rows (BL-09): ${h.frames("session.resume").last()}", leavesTranscriptOut(h.frames("session.resume").last()))

        // a turn runs: the rows are read once for it
        h.answerLatest("session.resume", deferred(running = true, inflightUser = "From the Mac", inflightAssistant = "Look"))
        runCurrent()
        assertEquals(2, h.frames("session.resume").size)
        assertFalse("read with its transcript: ${h.frames("session.resume").last()}", leavesTranscriptOut(h.frames("session.resume").last()))
        h.answerLatest(
            "session.resume",
            resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac", inflightAssistant = "Look"),
        )
        runCurrent()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("joined", "From the Mac", "Look", own = false)), watched)
        val join = resyncs.last()
        assertTrue(join.running)
        assertEquals("From the Mac", join.runningPrompt)
        assertEquals(TypedChatTurn("From the Mac", "Look", TypedChatTurn.Status.Sending, turnId = "joined"), join.turns?.last())

        h.transport.frame(delta("rt-1", 10, "t9", 4, "ing"))
        // a piece the server re-streams from the start of the segment lands inside what the rows hold: dropped
        h.transport.frame(delta("rt-1", 11, "t9", 2, "older than the rows"))
        h.transport.frame(complete("rt-1", 12))
        settle()
        assertEquals(
            listOf(
                TypedChatUpdate.TurnStarted("joined", "From the Mac", "Look", own = false),
                // the server's offset travels with the text: the screen is told where the piece continues from (TypedChat)
                TypedChatUpdate.Delta("ing", 4),
                // the complete carries the reply as the server finished it; a turn that streamed takes none of it (TypedChat)
                TypedChatUpdate.Reply("done"),
                TypedChatUpdate.Complete,
            ),
            watched,
        )
        // the turn ended: the server's rows are the truth about what it said
        assertEquals("read once more", 3, h.frames("session.resume").size)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", "assistant" to "Looking"))
        runCurrent()
        assertFalse(resyncs.last().running)
        assertEquals("Looking", resyncs.last().turns?.last()?.reply)
        assertEquals("a finished turn carries no id", null, resyncs.last().turns?.last()?.turnId)
    }

    @Test
    fun `a turn another device starts while the chat is open is shown when it starts`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, resyncs) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        assertTrue("nothing runs: the screen is as history left it", watched.isEmpty())

        h.transport.frame(start("rt-1", 20, "t7"))
        // the server appends a piece to its rows before it emits it: this one is in the rows the answer carries
        h.transport.frame(delta("rt-1", 21, "t7", 0, "Working"))
        settle()
        assertEquals("whose turn it is, is asked of the server", 2, h.frames("session.resume").size)
        assertTrue("nothing is shown before the answer", watched.isEmpty())
        h.answerLatest(
            "session.resume",
            resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac", inflightAssistant = "Working"),
        )
        runCurrent()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("t7", "From the Mac", "Working", own = false)), watched)
        val shown = resyncs.last()
        assertTrue(shown.running)
        assertEquals(TypedChatTurn("From the Mac", "Working", TypedChatTurn.Status.Sending, turnId = "t7"), shown.turns?.last())
    }

    @Test
    fun `another device's reply goes on after a commentary beside a tool call`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        h.answerLatest("session.resume", resumed(running = false))
        runCurrent()

        // the turn starts while the chat is open; the answer to "whose turn is it" comes after the first piece
        h.transport.frame(start("rt-1", 40, "t5"))
        h.transport.frame(delta("rt-1", 41, "t5", 0, "Let me "))
        settle()
        h.answerLatest("session.resume", resumed(running = true, inflightUser = "Check the backups", inflightAssistant = "Let me "))
        runCurrent()
        assertEquals(TypedChatUpdate.TurnStarted("t5", "Check the backups", "Let me ", own = false), watched.last())

        // the commentary ends, is sealed as the segment's end, and the answer streams as the next segment from offset 0
        h.transport.frame(delta("rt-1", 42, "t5", 7, "check."))
        h.transport.frame(interim("rt-1", 43, "t5", segment = 0, text = "Let me check."))
        h.transport.frame(delta("rt-1", 44, "t5", 0, "The backups", segment = 1))
        h.transport.frame(delta("rt-1", 45, "t5", 11, " are fine", segment = 1))
        settle()
        advanceUntilIdle()
        assertEquals(
            listOf(
                TypedChatUpdate.TurnStarted("t5", "Check the backups", "Let me ", own = false),
                TypedChatUpdate.Delta("check.", 7),
                TypedChatUpdate.Delta("The backups", 13),
                TypedChatUpdate.Delta(" are fine", 24),
            ),
            watched,
        )
    }

    @Test
    fun `a seal the answer's rows already hold is not counted again`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        h.answerLatest("session.resume", resumed(running = false))
        runCurrent()

        // the commentary and its seal both streamed before the answer: its rows end inside the second segment
        h.transport.frame(start("rt-1", 50, "t6"))
        h.transport.frame(delta("rt-1", 51, "t6", 0, "Looking now"))
        h.transport.frame(interim("rt-1", 52, "t6", segment = 0, text = "Looking now"))
        h.transport.frame(delta("rt-1", 53, "t6", 0, "All good", segment = 1))
        settle()
        h.answerLatest(
            "session.resume",
            resumed(running = true, inflightUser = "Status?", inflightAssistant = "Looking nowAll good"),
        )
        runCurrent()
        h.transport.frame(delta("rt-1", 54, "t6", 8, " today", segment = 1))
        settle()
        assertEquals(
            listOf(
                TypedChatUpdate.TurnStarted("t6", "Status?", "Looking nowAll good", own = false),
                TypedChatUpdate.Delta(" today", 19),
            ),
            watched,
        )
    }

    @Test
    fun `a join mid-answer continues from where the rows end, inside a later segment`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        // the rows end inside the answer's segment, 6 units into it: the first piece after them says so
        h.answerLatest("session.resume", deferred(running = true, inflightUser = "Status?", inflightAssistant = "Let me check.The ans"))
        runCurrent()
        h.answerLatest("session.resume", resumed(running = true, inflightUser = "Status?", inflightAssistant = "Let me check.The ans"))
        runCurrent()
        h.transport.frame(delta("rt-1", 60, "t8", 6, "wer", segment = 1))
        h.transport.frame(delta("rt-1", 61, "t8", 9, " is fine", segment = 1))
        settle()
        assertEquals(
            listOf(
                TypedChatUpdate.TurnStarted("joined", "Status?", "Let me check.The ans", own = false),
                TypedChatUpdate.Delta("wer", 20),
                TypedChatUpdate.Delta(" is fine", 23),
            ),
            watched,
        )
    }

    @Test
    fun `a join mid-commentary follows the answer that starts after it`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        // the rows end with the commentary; its seal comes next, then the answer from offset 0 of the next segment
        h.answerLatest("session.resume", deferred(running = true, inflightUser = "Status?", inflightAssistant = "Let me check."))
        runCurrent()
        h.answerLatest("session.resume", resumed(running = true, inflightUser = "Status?", inflightAssistant = "Let me check."))
        runCurrent()
        h.transport.frame(interim("rt-1", 62, "t8", segment = 0, text = "Let me check."))
        h.transport.frame(delta("rt-1", 63, "t8", 0, "All good", segment = 1))
        settle()
        assertEquals(
            listOf(
                TypedChatUpdate.TurnStarted("joined", "Status?", "Let me check.", own = false),
                TypedChatUpdate.Delta("All good", 13),
            ),
            watched,
        )
    }

    @Test
    fun `a hole in another device's reply is left to the rows`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, resyncs) = following(h)
        h.answerLatest("session.resume", resumed(running = false))
        runCurrent()

        h.transport.frame(start("rt-1", 70, "t2"))
        h.transport.frame(delta("rt-1", 71, "t2", 0, "One"))
        settle()
        h.answerLatest("session.resume", resumed(running = true, inflightUser = "Count", inflightAssistant = "One"))
        runCurrent()
        // a piece is missing between the rows and this one: nothing after it would be placed right
        h.transport.frame(delta("rt-1", 72, "t2", 5, "Two"))
        h.transport.frame(delta("rt-1", 73, "t2", 8, "Three"))
        h.transport.frame(complete("rt-1", 74))
        settle()
        assertEquals(
            listOf(TypedChatUpdate.TurnStarted("t2", "Count", "One", own = false), TypedChatUpdate.Reply("done"), TypedChatUpdate.Complete),
            watched,
        )
        assertEquals("the rows are read when the turn ends", 3, h.frames("session.resume").size)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Count", "assistant" to "One Two Three"))
        runCurrent()
        assertEquals("One Two Three", resyncs.last().turns?.last()?.reply)
    }

    @Test
    fun `the phone's prompt queued behind another device's turn waits for its own`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()

        val own = mutableListOf<TypedChatUpdate>()
        backgroundScope.launch { h.port.send("Phone prompt").collect { own += it } }
        runCurrent()
        h.answerLatest("prompt.submit", """{"status":"queued"}""")
        runCurrent()

        // another device's turn starts while the phone's prompt waits: the server says whose it is
        h.transport.frame(start("rt-1", 30, "t3"))
        h.transport.frame(delta("rt-1", 31, "t3", 0, "The Mac's reply"))
        settle()
        h.answerLatest(
            "session.resume",
            resumed(
                running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac",
                inflightUser = "From the Mac", inflightAssistant = "The Mac's reply", queued = "Phone prompt",
            ),
        )
        runCurrent()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("t3", "From the Mac", "The Mac's reply", own = false)), watched)
        assertTrue("the phone's own turn has none of it", own.isEmpty())
        h.transport.frame(complete("rt-1", 32))
        settle()
        assertEquals(TypedChatUpdate.Complete, watched.last())
        assertTrue("and no end either: that turn was not the phone's", own.isEmpty())

        // then the phone's turn starts: the server runs the phone's prompt now
        h.transport.frame(start("rt-1", 33, "t4"))
        h.transport.frame(delta("rt-1", 34, "t4", 0, "The phone's"))
        settle()
        h.answerLatest(
            "session.resume",
            resumed(
                running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", "assistant" to "Mac reply", "user" to "Phone prompt",
                inflightUser = "Phone prompt", inflightAssistant = "The phone's",
            ),
        )
        runCurrent()
        // the piece that streamed before the answer is in the answer: the phone's reply is not written twice
        assertEquals(listOf(TypedChatUpdate.TurnStarted("t4", "Phone prompt", "The phone's", own = true)), own)
        h.transport.frame(delta("rt-1", 35, "t4", 11, " reply"))
        h.transport.frame(complete("rt-1", 36))
        settle()
        assertEquals(TypedChatUpdate.Delta(" reply"), own[1])
        // the complete carries the reply as the server finished it (the fixture's "done"), then the end
        assertEquals(TypedChatUpdate.Reply("done"), own[2])
        assertEquals(TypedChatUpdate.Complete, own[3])
        // the watcher heard the other device's turn only (its start, the text its complete carried, its end)
        assertEquals("the watcher heard none of the phone's own turn", 3, watched.size)
    }

    @Test
    fun `the phone's own turn acknowledged as streaming is never asked about`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        h.answerLatest("session.resume", resumed(running = false))
        runCurrent()

        val own = mutableListOf<TypedChatUpdate>()
        backgroundScope.launch { h.port.send("Hi").collect { own += it } }
        runCurrent()
        h.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        runCurrent()
        h.transport.frame(start("rt-1", 1, "t1"))
        h.transport.frame(delta("rt-1", 2, "t1", 0, "Hello"))
        settle()
        assertEquals("no resume for a turn the server said it streams", 1, h.frames("session.resume").size)
        assertEquals(listOf(TypedChatUpdate.TurnStarted("t1", "", "", own = true), TypedChatUpdate.Delta("Hello")), own)
        assertTrue(watched.isEmpty())
    }

    @Test
    fun `a start that beats its ack is the phone's own by the rows, and the ack leaves nothing for the next start`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        h.answerLatest("session.resume", resumed(running = false))
        runCurrent()

        val own = mutableListOf<TypedChatUpdate>()
        backgroundScope.launch { h.port.send("Hi").collect { own += it } }
        runCurrent()
        // the server starts the run before it answers the prompt (the M0 probe): the start comes first
        h.transport.frame(start("rt-1", 1, "t1"))
        settle()
        assertEquals("decided by the rows: one resume, whose prompt runs", 2, h.frames("session.resume").size)
        h.answerLatest("session.resume", resumed(running = true, "user" to "Hi", inflightUser = "Hi"))
        runCurrent()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("t1", "Hi", "", own = true)), own)
        // the ack comes after the start already ran: it names no turn, so it must not leave the flag standing
        h.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        runCurrent()
        h.transport.frame(complete("rt-1", 2))
        settle()
        assertEquals(TypedChatUpdate.Complete, own.last())

        // another device's turn starts next: shown from its rows as another device's, never taken for the phone's own
        h.transport.frame(start("rt-1", 3, "t2"))
        h.transport.frame(delta("rt-1", 4, "t2", 0, "The Mac's reply"))
        settle()
        assertEquals("asked about, as any turn the phone did not start", 3, h.frames("session.resume").size)
        h.answerLatest(
            "session.resume",
            resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac", inflightAssistant = "The Mac's reply"),
        )
        runCurrent()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("t2", "From the Mac", "The Mac's reply", own = false)), watched)
        // the complete carries the reply as the server finished it (the fixture's "done"), then the end
        assertEquals("the phone's own send heard nothing of another device's turn", 3, own.size)
        assertTrue(own.last() is TypedChatUpdate.Complete)
    }

    @Test
    fun `a turn that starts while the phone's prompt is on its way is its own when the rows cannot be read`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        h.answerLatest("session.resume", resumed(running = false))
        runCurrent()

        val own = mutableListOf<TypedChatUpdate>()
        backgroundScope.launch { h.port.send("Hi").collect { own += it } }
        runCurrent()
        // the start beats the ack, and the resume it asks for gets no answer (a socket that dropped)
        h.transport.frame(start("rt-1", 1, "t1"))
        h.transport.frame(delta("rt-1", 2, "t1", 0, "Hello"))
        settle()
        assertEquals(2, h.frames("session.resume").size)
        advanceTimeBy(8_000L + 1)  // JOIN_RESUME_MS: the resume at the turn's start times out
        settle()
        // the prompt was on its way when the run started: nothing else could have started it
        assertEquals(listOf(TypedChatUpdate.TurnStarted("t1", "Hi", "", own = true), TypedChatUpdate.Delta("Hello")), own)
        assertTrue("the watcher was not given an empty turn of another device", watched.isEmpty())
        h.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        runCurrent()
        h.transport.frame(complete("rt-1", 3))
        settle()
        assertEquals(
            listOf(TypedChatUpdate.TurnStarted("t1", "Hi", "", own = true), TypedChatUpdate.Delta("Hello"), TypedChatUpdate.Reply("done"), TypedChatUpdate.Complete),
            own,
        )
        assertTrue(watched.isEmpty())
    }

    /** `message.start` as Hermes sends it: no payload, so no turn id (the capture of 2026-10-08). */
    private fun startOf(session: String, seq: Long) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"$session","seq":$seq}}"""

    private fun event(session: String, seq: Long, type: String, payload: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"$session","seq":$seq,"payload":$payload}}"""

    /** Answers the request the client sent as [id], once, as the server does. */
    private fun answerRequest(h: Harness, id: Int, result: String) {
        val wire = h.transport.sent.first { Regex("\"id\":$id[,}]").containsMatchIn(it) }
        h.transport.frame(TestFrames.respondTo(wire, result))
    }

    /**
     * The round of M2.0 (report, the Android finding): on a warm phone the question row of another device's turn came
     * with its first content, and a turn interrupted before any content left no row. Through the real controller, with
     * the chat opened as the screen opens it: the row is on screen from the turn's start, while Hermes only thinks.
     */
    @Test
    fun `a turn another device starts is on screen from its start, before any content`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        assertEquals("as the chat opens it is asked about twice: by the watcher and for its rows", 2, h.frames("session.resume").size)
        val idle = resumed(running = false, "user" to "Hi", "assistant" to "Hello")
        answerRequest(h, 2, idle)
        answerRequest(h, 3, idle)
        settle()
        assertEquals(1, controller.state.value.turns.size)

        // Hermes' order for a turn that thinks before it writes: a start without a payload, a title, thinking
        h.transport.frame(startOf("rt-1", 20))
        h.transport.frame(event("rt-1", 21, "session.title", """{"title":"Desert"}"""))
        h.transport.frame(event("rt-1", 22, "thinking.delta", """{"text":"pondering..."}"""))
        settle()
        assertEquals("asked whose it is, at the start", 3, h.frames("session.resume").size)
        answerRequest(
            h, 4,
            resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "Desert sentences", inflightUser = "Desert sentences"),
        )
        settle()
        val state = controller.state.value
        assertEquals("the question row is on screen while nothing is written yet", "Desert sentences", state.turns.last().prompt)
        assertEquals(TypedChatTurn.Status.Sending, state.turns.last().status)
        assertTrue("Stop is offered from the start", state.busy)
    }

    /**
     * The round of M2.0, the cause: Hermes' transcript is locked while a tool runs ("a non-interruptible tool may hold
     * it"), so the resume a turn's start asks for can wait longer than the phone does. The turn was shown without its
     * prompt for good. Now the server is asked again until it answers, and the prompt fills the row in.
     */
    @Test
    fun `a turn the server is slow to say is asked about again, and its prompt fills in when it answers`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()

        // another device's turn starts; the server does not answer in time
        h.transport.frame(startOf("rt-1", 80))
        settle()
        assertEquals(2, h.frames("session.resume").size)
        advanceTimeBy(8_000L + 1)  // JOIN_RESUME_MS
        settle()
        assertEquals("shown from its start meanwhile, without its prompt", listOf(TypedChatUpdate.TurnStarted("joined:1", "", "", own = false)), watched)
        assertEquals("asked again", 3, h.frames("session.resume").size)

        h.answerLatest(
            "session.resume",
            resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "Desert sentences", inflightUser = "Desert sentences"),
        )
        runCurrent()
        assertEquals(
            listOf(
                TypedChatUpdate.TurnStarted("joined:1", "", "", own = false),
                // the same turn, named now: the screen fills the prompt in and keeps what streamed
                TypedChatUpdate.TurnStarted("joined:1", "Desert sentences", "", own = false),
            ),
            watched,
        )
        assertEquals("and asked no further", 3, h.frames("session.resume").size)
        advanceTimeBy(8_000L + 1)
        settle()
        assertEquals(3, h.frames("session.resume").size)
    }

    @Test
    fun `a turn that ends before the server says whose it is is asked no further`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()

        h.transport.frame(startOf("rt-1", 80))
        settle()
        advanceTimeBy(8_000L + 1)
        settle()
        assertEquals("asked once more while it runs", 3, h.frames("session.resume").size)
        // interrupted before any content: the rows are read at its end, as after any turn the phone did not stream from its start
        h.transport.frame(complete("rt-1", 81))
        settle()
        assertEquals(4, h.frames("session.resume").size)
        advanceTimeBy(8_000L + 1)
        settle()
        assertEquals("the reading at its end is the last ask", 4, h.frames("session.resume").size)
        assertEquals(TypedChatUpdate.Complete, watched.last())
    }

    /** An approval Hermes asks for, in the captured shape (contract fixture), on the open chat's session. */
    private fun approvalAsked(srq: String, approvalId: String) =
        "{\"jsonrpc\":\"2.0\",\"id\":\"$srq\",\"method\":\"approval\",\"params\":{" +
            "\"session_id\":\"rt-1\",\"request_id\":\"$approvalId\",\"command\":\"rm -rf build\"," +
            "\"description\":\"Deletes the build folder\",\"choices\":[\"once\",\"session\",\"always\",\"deny\"]," +
            "\"tool_name\":\"bash\",\"allow_session\":true,\"allow_permanent\":false}}"

    private fun approvalOf(srq: String) =
        TypedChatUpdate.ApprovalAsked(TurnApproval(srq, "rm -rf build", "Deletes the build folder", allowSession = true, allowAlways = false))

    /** A piece of the reply a server sent without its stamps: no offset, no segment. */
    private fun plainDelta(session: String, seq: Long, text: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"$session","seq":$seq,""" +
            """"payload":{"text":"$text"}}}"""

    /** The request the resume lists as still open, in the contract's shape (`open_requests`). */
    private fun withOpenRequests(answer: String, srq: String, approvalId: String): String {
        val params = approvalAsked(srq, approvalId).substringAfter("\"params\":").removeSuffix("}")
        return answer.removeSuffix("}") + ""","open_requests":[{"id":"$srq","method":"approval","params":$params}]}"""
    }

    /**
     * karga #23: the runtime replaces its client — a new object on a new socket — after a park, on a wake, and
     * whenever the current one is not live. The follower of the open chat collected the client it started under for
     * good, and its router being on kept the turn's own listeners out of the way. After a return to the app the screen
     * heard nothing of the chat again: no reply text, no card (V, 2026-12-14: "stuck on Thinking, no reply ever").
     */
    @Test
    fun `the follower of the open chat follows the client the runtime replaces it with`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, resyncs) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()

        // the phone saw the chat to its last event; the app went to the background, and its return built a new client
        h.watermarks.setSeq("rt-1", 70)
        // (past the port's re-attach throttle, REATTACH_ONCE_MS: a while in another app)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        val wire = h.replaced()
        // the new client's catch-up: nothing was missed, and the reconnect re-attaches the open chat on the new socket
        wire.answerLatest("session.events.since", TestFrames.eventsSinceResult("e2", latestSeq = 70, truncated = false))
        runCurrent()
        val live = h.clients.value?.status?.value
        assertTrue(
            "the new socket is up, not $live; sent: ${wire.sent.map { it.take(70) }}",
            live is com.karga.android.net.TransportStatus.Online,
        )
        wire.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        settle()
        assertEquals("re-attached on the new socket", 1, wire.sent.count { it.contains("\"session.resume\"") })
        assertFalse(resyncs.last().running)

        // from here on, what the server says about the chat arrives on the new socket
        wire.frame(start("rt-1", 80, "t70"))
        settle()
        assertEquals("whose turn it is, is asked of the server on the new socket", 2, wire.sent.count { it.contains("\"session.resume\"") })
        wire.answerLatest(
            "session.resume",
            resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"),
        )
        settle()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("t70", "From the Mac", "", own = false)), watched)
        // and a question asked in that turn is on the screen
        wire.frame(approvalAsked("srq-70", "apr-70"))
        settle()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("t70", "From the Mac", "", own = false), approvalOf("srq-70")), watched)
        assertTrue(resyncs.last().running)
    }

    /**
     * karga #23, the phone's own turn: a message sent after the runtime replaced its client is answered on the new
     * socket, and its reply and its question reach the screen ("his message shows as sent, nothing comes back").
     */
    @Test
    fun `the phone's own turn after the client was replaced is routed once, on the new socket`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()

        // the app was in the background; its return built a new client, and nothing was missed
        h.watermarks.setSeq("rt-1", 70)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        val wire = h.replaced()
        wire.answerLatest("session.events.since", TestFrames.eventsSinceResult("e2", latestSeq = 70, truncated = false))
        runCurrent()
        wire.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        settle()

        val own = mutableListOf<TypedChatUpdate>()
        backgroundScope.launch { h.port.send("Hello there").collect { own += it } }
        runCurrent()
        assertEquals("sent on the new socket", 1, wire.sent.count { it.contains("\"prompt.submit\"") })
        assertEquals("and on the old one, none", 0, h.frames("prompt.submit").size)
        wire.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        runCurrent()

        wire.frame(start("rt-1", 80, "t80"))
        settle()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("t80", "", "", own = true)), own)
        wire.frame(plainDelta("rt-1", 81, "Hello"))
        settle()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("t80", "", "", own = true), TypedChatUpdate.Delta("Hello")), own)
        wire.frame(approvalAsked("srq-81", "apr-81"))
        settle()
        assertEquals(
            listOf(TypedChatUpdate.TurnStarted("t80", "", "", own = true), TypedChatUpdate.Delta("Hello"), approvalOf("srq-81")),
            own,
        )
        assertTrue("nothing of the phone's own turn goes to the chat's other turns", watched.isEmpty())
    }

    /**
     * karga #22: the bot waits on a question when the connection drops. The reconnect re-attached the chat from the
     * transcript, and a question is in no transcript: the turn came back without its card, and the question the server
     * re-listed was dropped as one already shown (V, 2026-12-14: "only Thinking, nothing to answer"). The card goes
     * with the rows now.
     */
    @Test
    fun `a question the bot waits on is on the turn the reconnect re-attaches`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (_, resyncs) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()

        // the phone's own turn, and a question asked in it
        backgroundScope.launch { h.port.send("Which one?").collect {} }
        runCurrent()
        h.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        runCurrent()
        h.transport.frame(start("rt-1", 80, "t80"))
        h.transport.frame(approvalAsked("srq-81", "apr-81"))
        settle()
        assertTrue("shown live", resyncs.isEmpty())

        // the socket drops; the runtime builds a new client, whose catch-up lists the question as still open
        h.watermarks.setSeq("rt-1", 80)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        val wire = h.replaced()
        val params = approvalAsked("srq-81", "apr-81").substringAfter("\"params\":").removeSuffix("}")
        wire.answerLatest(
            "session.events.since",
            TestFrames.eventsSinceResult("e2", latestSeq = 81, truncated = false, openRequestsJson = """[{"id":"srq-81","method":"approval","params":$params}]"""),
        )
        runCurrent()
        // the re-attach reads the chat: its turn runs, and the request is listed as open
        wire.answerLatest(
            "session.resume",
            withOpenRequests(resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "Which one?", inflightUser = "Which one?"), "srq-81", "apr-81"),
        )
        settle()
        val after = resyncs.last()
        assertTrue(after.running)
        assertEquals("the card goes with the rows, on the running turn", listOf(approvalOf("srq-81")), after.waiting)
    }

    /** Answers the newest frame of [method] with a refusal, as Hermes does; [data] is the error's data. */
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

    /** `session.resume`'s answer with the transcript left out (`defer_history`, Hermes 1.0.0): what runs, and nothing else. */
    private fun deferred(running: Boolean, inflightUser: String? = null, inflightAssistant: String = "") =
        """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":2,"messages":[],"hydrating":false,"running":$running,"info":{}""" +
            (if (running) ""","inflight":{"user":${if (inflightUser == null) "null" else "\"$inflightUser\""},"assistant":"$inflightAssistant","streaming":true}""" else "") + "}"

    /**
     * `session.resume`'s answer with the rows as raw JSON: a notice row carries its `display_kind`, as Hermes writes it
     * (`auto_continue`); [inflight] is the inflight member, empty when nothing runs.
     */
    private fun resumedRows(running: Boolean, rows: String, inflight: String = "") =
        """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":0,"messages":[$rows],"running":$running,"info":{}$inflight}"""

    /**
     * The chat is on screen as a launch leaves it: its rows were read for the screen ([GatewayChatPort.history]), so a
     * return to the app and a reconnect that missed nothing trust the screen to hold them (BL-08). The follower's join
     * is answered before, as the setups that follow it expect.
     */
    private suspend fun TestScope.restored(h: Harness) {
        val restoring = backgroundScope.async { h.port.history() }
        runCurrent()
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        assertEquals("the rows, as turns", listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete)), (restoring.await() as ChatOpen.Opened).turns)
    }

    /** The open chat on screen with its rows, nothing running, its follower joined: what a launch or an open leaves. */
    private suspend fun TestScope.screenReady(h: Harness) {
        following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        restored(h)
    }

    /** Answers the replay request of the chat [session] on this socket: whole, or cut by the server. */
    private fun ScriptedTransport.answerReplayOf(session: String, latestSeq: Long, truncated: Boolean) {
        val request = sent.last { it.contains("\"session.events.since\"") && it.contains("\"session_id\":\"$session\"") }
        frame(TestFrames.respondTo(request, TestFrames.eventsSinceResult("e2", latestSeq = latestSeq, truncated = truncated)))
    }

    private fun ScriptedTransport.resumesReadingRows(): Int = sent.count { it.contains("\"session.resume\"") && !leavesTranscriptOut(it) }

    /** The phone's own turn with the first piece of its reply on screen, on the first socket; what the screen was shown. */
    private suspend fun TestScope.ownTurnStarted(h: Harness): MutableList<TypedChatUpdate> {
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        restored(h)
        val own = mutableListOf<TypedChatUpdate>()
        backgroundScope.launch { h.port.send("Look this up").collect { own += it } }
        runCurrent()
        h.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        runCurrent()
        h.transport.frame(start("rt-1", 80, "t80"))
        h.transport.frame(plainDelta("rt-1", 81, "Hello"))
        settle()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("t80", "", "", own = true), TypedChatUpdate.Delta("Hello")), own)
        return own
    }

    /** An event as a replay answer lists it (`events.since`): its params object, not the frame around it. */
    private fun params(frame: String) = frame.substringAfter("\"params\":").removeSuffix("}")

    /** The phone kept the chat on disk up to seq 80 only; the app was in the background, and its return built a new client. */
    private suspend fun TestScope.droppedAndReplaced(h: Harness): ScriptedTransport {
        h.watermarks.setSeq("rt-1", 80)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        return h.replaced()
    }

    /**
     * karga #23: a reconnect re-attached the chat from the whole transcript, every time (V's chat: 553 KB, 16 s, on
     * each return to the app). A replay that missed nothing brought every event already, so the re-attach now asks
     * for the chat without its transcript, and the screen's turns are left as the replay left them. The replay starts
     * from the watermark kept on disk, which can be older than what the screen was shown: what the screen has is not
     * routed twice.
     */
    @Test
    fun `a reconnect that missed nothing re-attaches without reading the transcript`() = wired { h ->
        val own = ownTurnStarted(h)
        val (_, resyncs) = following(h)
        val wire = droppedAndReplaced(h)

        // the replay brings the piece the screen has, and one more
        wire.answerLatest(
            "session.events.since",
            TestFrames.eventsSinceResult(
                "e2", latestSeq = 82, truncated = false,
                eventsJson = "[" + params(plainDelta("rt-1", 81, "Hello")) + "," + params(plainDelta("rt-1", 82, " there")) + "]",
            ),
        )
        runCurrent()
        val asked = wire.sent.first { it.contains("\"session.resume\"") }
        assertTrue("the transcript is left out: $asked", asked.contains("\"defer_history\":true"))
        wire.answerLatest("session.resume", deferred(running = true, inflightUser = "Look this up", inflightAssistant = "Hello there"))
        settle()

        assertEquals("the reply goes on, and nothing is said twice", listOf(TypedChatUpdate.TurnStarted("t80", "", "", own = true), TypedChatUpdate.Delta("Hello"), TypedChatUpdate.Delta(" there")), own)
        val after = resyncs.last()
        assertTrue(after.running)
        assertNull("the screen's turns are left as they are", after.turns)
    }

    /** karga #23: a replay the server had to cut cannot be trusted to hold everything: the transcript is read as before. */
    @Test
    fun `a reconnect whose replay was cut reads the transcript`() = wired { h ->
        ownTurnStarted(h)
        val (_, resyncs) = following(h)
        val wire = droppedAndReplaced(h)
        wire.answerLatest("session.events.since", TestFrames.eventsSinceResult("e2", latestSeq = 82, truncated = true))
        runCurrent()
        val asked = wire.sent.first { it.contains("\"session.resume\"") }
        assertFalse("asked with its transcript: $asked", asked.contains("\"defer_history\":true"))
        wire.answerLatest(
            "session.resume",
            resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "Look this up", inflightUser = "Look this up", inflightAssistant = "Hello"),
        )
        settle()
        assertTrue(resyncs.last().running)
        // the turn the router already knows keeps its id
        assertEquals(TypedChatTurn("Look this up", "Hello", TypedChatTurn.Status.Sending, turnId = "t80"), resyncs.last().turns?.last())
    }

    /**
     * karga #23: the replay was whole but the reply's end never reached the screen (the router still says the turn
     * runs, the server says nothing does). The transcript is read for it, once.
     */
    @Test
    fun `a reconnect that missed nothing but the reply's end reads the transcript for it`() = wired { h ->
        ownTurnStarted(h)
        val (_, resyncs) = following(h)
        val wire = droppedAndReplaced(h)
        wire.answerLatest("session.events.since", TestFrames.eventsSinceResult("e2", latestSeq = 81, truncated = false))
        runCurrent()
        wire.answerLatest("session.resume", deferred(running = false))
        runCurrent()
        assertEquals("asked again, with its transcript", 2, wire.sent.count { it.contains("\"session.resume\"") })
        wire.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello", "user" to "Look this up", "assistant" to "Done"))
        settle()
        assertFalse(resyncs.last().running)
        assertEquals("Done", resyncs.last().turns?.last()?.reply)
    }

    /**
     * BL-08: the launch's open has not delivered the chat's rows (its read was refused, or still waits), and the socket
     * drops and comes back with a whole replay. The screen holds none of the chat, so the re-attach reads them, once.
     */
    @Test
    fun `a reconnect with none of the chat on screen reads the rows, though the replay is whole`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (_, resyncs) = following(h)
        h.answerLatest("session.resume", deferred(running = false))
        runCurrent()
        assertTrue("nothing was read: the follower's join asked without the rows", h.frames("session.resume").all(::leavesTranscriptOut))
        val wire = droppedAndReplaced(h)
        wire.answerLatest("session.events.since", TestFrames.eventsSinceResult("e2", latestSeq = 81, truncated = false))
        runCurrent()
        assertEquals("the re-attach asks for the transcript: the screen holds none of it", 1, wire.sent.count { it.contains("\"session.resume\"") && !leavesTranscriptOut(it) })
        wire.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        settle()
        assertEquals("and the rows go to the screen", listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete)), resyncs.last().turns)
        assertEquals("read once", 1, wire.sent.count { it.contains("\"session.resume\"") })
    }

    /**
     * S1 (the review of M2.0): an approval Hermes asked inside the resume's round trip at a turn's start was routed
     * at once, before TurnStarted: it landed on the turn before the foreign one. Requests wait with the events.
     */
    @Test
    fun `an approval asked while the server is asked about a turn is shown on that turn`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()

        // another device's turn starts; the server is slow to say whose; Hermes asks for an approval meanwhile
        h.transport.frame(start("rt-1", 80, "t70"))
        settle()
        h.transport.frame(approvalAsked("srq-70", "apr-70"))
        settle()
        assertTrue("nothing is shown before the answer", watched.isEmpty())

        h.answerLatest("session.resume", resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"))
        settle()
        assertEquals(
            listOf(TypedChatUpdate.TurnStarted("t70", "From the Mac", "", own = false), approvalOf("srq-70")),
            watched,
        )
    }

    /**
     * S2 (the review): the follower of the chat replaced ended after its successor began, and switched the router
     * off under it; the phone's next send then routed every event a second time beside the router.
     */
    @Test
    fun `a chat opened in another's place keeps the router on, and the phone's next send is routed once`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        val second = resumed(running = false).replace("rt-1", "rt-2").replace("stored-1", "stored-2")

        // another chat is opened in its place: the follower of the first ends after the second began
        backgroundScope.launch { h.port.openChat("stored-2") }
        runCurrent()
        h.answerLatest("session.resume", second)
        settle()
        assertEquals("the new chat's follower asks about it", 3, h.frames("session.resume").size)
        h.answerLatest("session.resume", second)
        settle()

        val own = mutableListOf<TypedChatUpdate>()
        backgroundScope.launch { h.port.send("Hi").collect { own += it } }
        runCurrent()
        h.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        runCurrent()
        h.transport.frame(start("rt-2", 90, "t80"))
        settle()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("t80", "", "", own = true)), own)
        h.transport.frame(delta("rt-2", 91, "t80", 0, "Hello"))
        settle()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("t80", "", "", own = true), TypedChatUpdate.Delta("Hello")), own)
        assertEquals("the phone's own turn, acknowledged as streaming, is never asked about", 3, h.frames("session.resume").size)
    }

    /**
     * S3 (the review): a turn of the phone's own that failed, with a prompt of its own steered into it, closed the
     * send's channel and sent on it in the next line; the throw ended the listening for the chat for good.
     */
    @Test
    fun `a failed turn of the phone's own with a prompt steered into it ends it, and the listening goes on`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()

        val first = mutableListOf<TypedChatUpdate>()
        backgroundScope.launch { try { h.port.send("First").collect { first += it } } catch (failure: IOException) { first += TypedChatUpdate.Complete } }
        runCurrent()
        h.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        runCurrent()
        h.transport.frame(start("rt-1", 80, "t90"))
        settle()
        assertEquals(TypedChatUpdate.TurnStarted("t90", "", "", own = true), first.last())

        // a second prompt is steered into the running turn: its send's flow ends with the turn's. Before karga-dev #13
        // that end was an exception the screen read as the user's Stop; it is now the turn's own account of the failure.
        var steeredEnd: Throwable? = null
        var steeredClosed = false
        val steered = mutableListOf<TypedChatUpdate>()
        backgroundScope.launch {
            try {
                h.port.send("Steered").collect { steered += it }
                steeredClosed = true
            } catch (failure: IOException) {
                steeredEnd = failure
            }
        }
        runCurrent()
        h.answerLatest("prompt.submit", """{"status":"steered"}""")
        runCurrent()

        // the turn fails
        h.transport.frame(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"rt-1","seq":81,""" +
                """"payload":{"text":"","status":"error","error":"The provider is down"}}}""",
        )
        settle()
        assertEquals(TypedChatUpdate.Failed("The provider is down"), steered.last())
        assertNull("a failed turn closes the send's flow, not with an exception", steeredEnd)
        assertTrue("the flow ended", steeredClosed)

        // nothing was thrown into the listening: a turn another device starts next is shown
        h.transport.frame(start("rt-1", 90, "t91"))
        settle()
        h.answerLatest("session.resume", resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"))
        settle()
        assertEquals(TypedChatUpdate.TurnStarted("t91", "From the Mac", "", own = false), watched.last())
    }

    /** karga-dev #13: Hermes' live wait line, on the phone's own turn and on another device's. */
    @Test
    fun `thinking lines are the wait line, on the phone's own turn and on another device's`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()

        val own = mutableListOf<TypedChatUpdate>()
        backgroundScope.launch { try { h.port.send("Rate limited?").collect { own += it } } catch (_: IOException) {} }
        runCurrent()
        h.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        runCurrent()
        h.transport.frame(start("rt-1", 79, "t90"))
        settle()
        h.transport.frame(event("rt-1", 80, "thinking.delta", """{"text":"⏳ rate limited — retrying in 30s (attempt 2/5)"}"""))
        settle()
        assertEquals(TypedChatUpdate.Waiting("⏳ rate limited — retrying in 30s (attempt 2/5)"), own.last())
        // the provider answers again: Hermes clears the line
        h.transport.frame(event("rt-1", 81, "thinking.delta", """{"text":""}"""))
        settle()
        assertEquals(TypedChatUpdate.Waiting(""), own.last())
    }

    /** karga-dev #13: the fallback switch is Hermes' own `fallback` kind of status line, not the goal's. */
    @Test
    fun `a fallback switch is a wait line on the turn`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()

        val own = mutableListOf<TypedChatUpdate>()
        backgroundScope.launch { try { h.port.send("Hi").collect { own += it } } catch (_: IOException) {} }
        runCurrent()
        h.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        runCurrent()
        h.transport.frame(start("rt-1", 79, "t90"))
        settle()
        h.transport.frame(event("rt-1", 80, "status.update", """{"kind":"fallback","text":"⚠ Fallback active: glm-5.3 via zai — rate limit: 429 Too Many Requests"}"""))
        settle()
        assertEquals(TypedChatUpdate.Waiting("⚠ Fallback active: glm-5.3 via zai — rate limit: 429 Too Many Requests"), own.last())
        // a goal line still goes to the goal banner, not to the turn
        h.transport.frame(event("rt-1", 81, "status.update", """{"kind":"goal","text":"✓ Goal achieved"}"""))
        settle()
        assertEquals(TypedChatUpdate.Waiting("⚠ Fallback active: glm-5.3 via zai — rate limit: 429 Too Many Requests"), own.last())
    }

    /**
     * The review's first nit, the cold-open half of C05: a request the resume lists in `open_requests` showed no
     * card, at a join or on a cold open (the client remembered only what the event replay listed).
     */
    @Test
    fun `a request the rows list as open is shown on the turn it was asked in, once, and is answered`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        // asked about without the rows, then the rows read once (BL-09): both answers list the request
        h.answerLatest("session.resume", withOpenRequests(deferred(running = true, inflightUser = "From the Mac"), "srq-71", "apr-71"))
        runCurrent()
        h.answerLatest("session.resume", withOpenRequests(resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"), "srq-71", "apr-71"))
        settle()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("joined", "From the Mac", "", own = false), approvalOf("srq-71")), watched)

        // the rows are read again (a cold open reads them once more): the same request is not shown twice
        backgroundScope.launch { h.port.openChat("stored-1") }
        runCurrent()
        h.answerLatest("session.resume", withOpenRequests(resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"), "srq-71", "apr-71"))
        settle()
        assertEquals(1, watched.count { it is TypedChatUpdate.ApprovalAsked })

        assertTrue(h.port.answer("srq-71", TurnApprovalAnswer.Once))
        settle()
        val sent = h.frames("approval.respond").single()["params"]!!.jsonObject
        assertEquals("apr-71", sent["request_id"]!!.jsonPrimitive.content)
    }

    /** The review's nit: a piece the server stamps with no offset moved where the screen shows, not where the stream ends. */
    @Test
    fun `pieces a server sends without a stamp are placed one after the other, across a seal`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()

        // another device's turn, seen from its start
        h.transport.frame(startOf("rt-1", 80))
        settle()
        h.answerLatest("session.resume", resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "Desert sentences", inflightUser = "Desert sentences"))
        settle()
        h.transport.frame(plainDelta("rt-1", 81, "Hello"))
        settle()
        h.transport.frame(plainDelta("rt-1", 82, " world"))
        settle()
        // a commentary closes the reply's segment; the answer streams as the next one, stamped
        h.transport.frame(interim("rt-1", 83, "joined:1", 0, "Checking the map", alreadyStreamed = false))
        settle()
        h.transport.frame(delta("rt-1", 84, "joined:1", 0, "!", segment = 1))
        settle()
        assertEquals(
            listOf(
                TypedChatUpdate.TurnStarted("joined:1", "Desert sentences", "", own = false),
                TypedChatUpdate.Delta("Hello", 0),
                TypedChatUpdate.Delta(" world", 5),
                TypedChatUpdate.Delta("!", 11),
            ),
            watched,
        )
    }

    /**
     * karga-dev #27: the top bar's reads fire as a chat opens. A stored chat is resumed first, and only then is it the
     * current chat. A read that went out meanwhile asked for the chat that was on screen before, or named no chat, and
     * Hermes answered the bot's default: the phone showed `Max` over a chat set to Medium, until a reconnect made the
     * app read again. A read for the chat on screen waits for the open, and asks for that chat.
     */
    @Test
    fun `a read for the chat on screen waits for the chat being opened, and asks for that chat`() = wired { h ->
        // a new chat of the bot was on screen: the phone holds no session
        assertNull(h.sessions.own())
        val opening = backgroundScope.async { h.port.openChat("stored-9") }
        runCurrent()
        assertEquals("the stored chat is resumed first", 1, h.frames("session.resume").size)

        // its transcript is on its way, and the top bar reads the chat's level and its context now
        val level = backgroundScope.async { h.port.reasoningEffort() }
        val usage = backgroundScope.async { h.port.contextUsage() }
        runCurrent()
        assertEquals("nothing is asked about a chat that is not open yet: ${h.transport.sent.map { it.take(60) }}", 0, h.frames("config.get").size)
        assertEquals(0, h.frames("session.usage").size)
        assertFalse("the reads wait", level.isCompleted || usage.isCompleted)

        h.answerLatest(
            "session.resume",
            resumed(running = false, "user" to "Hi", "assistant" to "Hello").replace("\"rt-1\"", "\"rt-9\"").replace("\"stored-1\"", "\"stored-9\""),
        )
        runCurrent()
        opening.await()
        assertEquals("stored-9", h.sessions.own()?.storedSessionId)
        fun sessionOf(frame: JsonObject): String? = frame["params"]!!.jsonObject["session_id"]?.jsonPrimitive?.content
        assertEquals("the level is asked for the chat that was opened", "rt-9", sessionOf(h.frames("config.get").single()))
        assertEquals("and so is its context", "rt-9", sessionOf(h.frames("session.usage").single()))
        h.answerLatest("config.get", """{"value":"medium"}""")
        h.answerLatest("session.usage", """{"model":"m-9","context_used":10,"context_max":100,"context_percent":10}""")
        runCurrent()
        assertEquals("medium", level.await())
        assertEquals("m-9", usage.await()?.model)
    }

    /**
     * The same after a reconnect: the open chat is re-attached, and the server may give it another runtime id (it
     * restarted while the phone was away). The reads that fire as the connection is back wait for that, and ask with
     * the id the chat has now.
     */
    @Test
    fun `a read for the chat on screen waits for its re-attach, and asks with the runtime id the chat has now`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        // its follower is on, as it is while the chat is on screen
        following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()

        // the app was in another app; its return built a new client, and nothing was missed
        h.watermarks.setSeq("rt-1", 70)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        val wire = h.replaced()
        wire.answerLatest("session.events.since", TestFrames.eventsSinceResult("e2", latestSeq = 70, truncated = false))
        runCurrent()
        assertEquals("the re-attach is asked for", 1, wire.sent.count { it.contains("\"session.resume\"") })

        // the connection is back, so the top bar reads the chat's level again now
        val level = backgroundScope.async { h.port.reasoningEffort() }
        runCurrent()
        assertEquals("nothing is asked until the chat is re-attached", 0, wire.sent.count { it.contains("\"config.get\"") })
        assertFalse(level.isCompleted)

        wire.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello").replace("\"rt-1\"", "\"rt-2\""))
        settle()
        val asked = Json.parseToJsonElement(wire.sent.single { it.contains("\"config.get\"") }).jsonObject
        assertEquals("rt-2", asked["params"]!!.jsonObject["session_id"]!!.jsonPrimitive.content)
        wire.answerLatest("config.get", """{"value":"medium"}""")
        runCurrent()
        assertEquals("medium", level.await())
    }

    /**
     * karga-dev #27: a new chat after a stored one is a chat with no session: the record of the chat before is cleared
     * a moment later, and until then it is not the new chat's. The phone showed the chat before's level over a new chat.
     */
    @Test
    fun `a new chat after a stored one is asked about as no chat, never as the chat before`() = wired { h ->
        val opening = backgroundScope.async { h.port.openChat("stored-9") }
        runCurrent()
        h.answerLatest(
            "session.resume",
            resumed(running = false, "user" to "Hi", "assistant" to "Hello").replace("\"rt-1\"", "\"rt-9\"").replace("\"stored-1\"", "\"stored-9\""),
        )
        runCurrent()
        opening.await()
        assertEquals("rt-9", h.sessions.own()?.runtimeSessionId)

        // New chat: the screen has left the chat; its record is cleared in the background, and is still there now
        h.port.leaveChat()
        val level = backgroundScope.async { h.port.reasoningEffort() }
        runCurrent()
        val asked = h.frames("config.get").single()["params"]!!.jsonObject
        assertFalse("asked about no chat: $asked", asked.containsKey("session_id"))
        h.answerLatest("config.get", """{"value":"max"}""")
        runCurrent()
        assertEquals("the bot's default, the level a new chat runs at", "max", level.await())
    }

    /** The same for a pick on a new chat: it opens a session of its own, never the chat before's. */
    @Test
    fun `a pick on a new chat opens a session of its own, never the chat before's`() = wired { h ->
        val opening = backgroundScope.async { h.port.openChat("stored-9") }
        runCurrent()
        h.answerLatest(
            "session.resume",
            resumed(running = false, "user" to "Hi", "assistant" to "Hello").replace("\"rt-1\"", "\"rt-9\"").replace("\"stored-1\"", "\"stored-9\""),
        )
        runCurrent()
        opening.await()

        h.port.leaveChat()
        val pick = backgroundScope.async { h.port.setReasoningEffort("low") }
        runCurrent()
        assertEquals("a session is opened for the new chat", 1, h.frames("session.create").size)
        assertTrue("nothing is set on the chat before", h.frames("config.set").isEmpty())
        h.answerLatest("session.create", """{"session_id":"rt-12","stored_session_id":"stored-12","message_count":0,"messages":[],"info":{}}""")
        runCurrent()
        assertEquals("rt-12", h.frames("config.set").single()["params"]!!.jsonObject["session_id"]!!.jsonPrimitive.content)
        h.answerLatest("config.set", """{"key":"reasoning","value":"low"}""")
        runCurrent()
        assertEquals(SettingResult.Taken, pick.await())
    }

    /**
     * The launch restore is settled the same way: the app starts on the last chat, the top bar reads as the screen
     * comes up, and the server may give the chat another runtime id than the one the phone remembers. The read waits
     * for the restore, and asks with the id the chat has now.
     */
    @Test
    fun `a read at a launch waits for the chat's restore, and asks with the runtime id the chat has now`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-old"))
        val restoring = backgroundScope.async { h.port.history() }
        val level = backgroundScope.async { h.port.reasoningEffort() }
        runCurrent()
        assertEquals("the last chat is resumed first", 1, h.frames("session.resume").size)
        assertEquals("nothing is asked until it is restored: ${h.transport.sent.map { it.take(60) }}", 0, h.frames("config.get").size)

        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        restoring.await()
        fun sessionOf(frame: JsonObject): String? = frame["params"]!!.jsonObject["session_id"]?.jsonPrimitive?.content
        assertEquals("asked for the chat as the server holds it now", "rt-1", sessionOf(h.frames("config.get").single()))
        h.answerLatest("config.get", """{"value":"medium"}""")
        runCurrent()
        assertEquals("medium", level.await())
    }

    // ── karga #29: back in the app with the socket up ───────────────────────────────────────────────

    /**
     * karga #29: the app went to the background while the bot wrote, and came back on the notification with the socket
     * it had (K53 keeps it warm; a live turn holds it). No reconnect came to re-attach the chat, the reply's end never
     * reached the router, and the screen sat on "Thinking" while the server had been idle for minutes. The return asks
     * the server about the chat without the transcript; told that nothing runs, it reads the transcript for the end.
     */
    @Test
    fun `back in the app with the socket up, a reply the server finished is ended from its rows`() = wired { h ->
        val own = ownTurnStarted(h)
        val (_, resyncs) = following(h)
        // the harness follows the chat a second time for the resyncs; that follower's join is answered, nothing running
        // that it need show. The phone's own turn is the router's, untouched
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        // the server finished the turn, but its end never reached this phone: the router and the screen still show it running
        val asked = h.frames("session.resume").size
        returning(h)
        assertEquals("asked about once", asked + 1, h.frames("session.resume").size)
        assertTrue("without the transcript: ${h.frames("session.resume").last()}", leavesTranscriptOut(h.frames("session.resume").last()))
        h.answerLatest("session.resume", deferred(running = false))
        runCurrent()
        assertEquals("the server says nothing runs, as the router shows a reply: the transcript is read for its end", asked + 2, h.frames("session.resume").size)
        assertFalse("read with its transcript: ${h.frames("session.resume").last()}", leavesTranscriptOut(h.frames("session.resume").last()))
        h.answerLatest(
            "session.resume",
            resumed(running = false, "user" to "Hi", "assistant" to "Hello", "user" to "Look this up", "assistant" to "Hello there"),
        )
        settle()
        assertFalse(resyncs.last().running)
        assertEquals("the reply's end, as the server holds it", TypedChatTurn("Look this up", "Hello there", TypedChatTurn.Status.Complete), resyncs.last().turns?.last())
        assertTrue("nothing of the settle goes down the send's flow", own.size == 2)
    }

    /** The reply on screen is the one the server streams: it is left to its stream, and nothing is read (karga #23). */
    @Test
    fun `back in the app while the reply on screen still streams on the server, the transcript is not read`() = wired { h ->
        val own = ownTurnStarted(h)
        val (_, resyncs) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        val asked = h.frames("session.resume").size
        returning(h)
        h.answerLatest("session.resume", deferred(running = true, inflightUser = "Look this up", inflightAssistant = "Hello"))
        runCurrent()
        assertEquals("the transcript is not read: the screen's turns are left as they are", asked + 1, h.frames("session.resume").size)
        assertNull(resyncs.last().turns)
        assertTrue(resyncs.last().running)
        // and the reply goes on
        h.transport.frame(plainDelta("rt-1", 82, " there"))
        settle()
        assertEquals(TypedChatUpdate.Delta(" there"), own.last())
    }

    /** An idle chat, back in the app: one small ask, and nothing read. */
    @Test
    fun `back in an idle chat, the server is asked about once and nothing is read`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (_, resyncs) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        restored(h)
        val asked = h.frames("session.resume").size
        returning(h)
        assertEquals(asked + 1, h.frames("session.resume").size)
        h.answerLatest("session.resume", deferred(running = false))
        settle()
        assertEquals("nothing is read for a chat where nothing runs", asked + 1, h.frames("session.resume").size)
        assertTrue("and nothing is said about it", resyncs.isEmpty())
    }

    /** BL-08: back in an idle chat whose rows the screen never got (the open that was to bring them was refused): they are read. */
    @Test
    fun `back in an idle chat with none of its rows on screen, they are read`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (_, resyncs) = following(h)
        h.answerLatest("session.resume", deferred(running = false))
        runCurrent()
        val asked = h.frames("session.resume").size
        returning(h)
        h.answerLatest("session.resume", deferred(running = false))
        runCurrent()
        assertEquals("the transcript is read although nothing runs", asked + 2, h.frames("session.resume").size)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        settle()
        assertEquals(listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete)), resyncs.last().turns)
        assertFalse(resyncs.last().running)
    }

    /**
     * karga #29: a turn the server started that the router never saw (its start went by while the app was away): on the
     * return the server says one runs, the transcript is read, and the screen is shown the turn from its rows.
     */
    @Test
    fun `back in the app, a turn the server started meanwhile is shown from its rows`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (_, resyncs) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        val asked = h.frames("session.resume").size
        returning(h)
        h.answerLatest("session.resume", deferred(running = true, inflightUser = "From the Mac", inflightAssistant = "Working"))
        runCurrent()
        assertEquals("the transcript is read for the turn's row", asked + 2, h.frames("session.resume").size)
        h.answerLatest(
            "session.resume",
            resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac", inflightAssistant = "Working"),
        )
        settle()
        assertTrue(resyncs.last().running)
        assertEquals(TypedChatTurn("From the Mac", "Working", TypedChatTurn.Status.Sending, turnId = "joined"), resyncs.last().turns?.last())
    }

    /**
     * karga #29: a turn the bot starts on its own can go out as one final message, with no piece before it (the gateway
     * logged `streamed=False`). The complete carries the text; the screen shows it from there, before the rows are read.
     */
    @Test
    fun `a turn that streamed nothing shows the text its complete carries`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        val idle = resumed(running = false, "user" to "Hi", "assistant" to "Hello")
        answerRequest(h, 2, idle)
        answerRequest(h, 3, idle)
        settle()
        assertEquals(1, controller.state.value.turns.size)

        // another device's turn starts; nothing of its reply is ever streamed
        h.transport.frame(start("rt-1", 90, "t9"))
        settle()
        answerRequest(h, 4, resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"))
        settle()
        assertTrue(controller.state.value.busy)
        assertEquals("", controller.state.value.turns.last().reply)
        h.transport.frame(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"rt-1","seq":91,""" +
                """"payload":{"text":"Done: the backups are fine.","status":"complete"}}}""",
        )
        settle()
        val state = controller.state.value
        assertFalse("the turn ended on the phone", state.busy)
        assertEquals("Done: the backups are fine.", state.turns.last().reply)
        assertEquals(TypedChatTurn("From the Mac", "Done: the backups are fine.", TypedChatTurn.Status.Complete), state.turns.last().copy(turnId = null))
        // the rows are read once more, as after any turn the phone did not stream from its start: the chat's load, the
        // follower's join, the ask at the turn's start, and this one
        assertEquals("the rows are read at its end", 4, h.frames("session.resume").size)
    }

    /**
     * karga #29: the bot goes on by itself (a finished background job, a continuation): Hermes stamps the turn
     * `auto_continue` and keeps the original prompt on its record. The screen showed that prompt again as a new bubble
     * under the reply it already had. The turn is the one before it, writing again; its new part streams onto it.
     */
    @Test
    fun `a turn the bot starts on its own writes on the turn before it, and its prompt is not drawn again`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        answerRequest(
            h, 2,
            resumedRows(running = false, """{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"},{"role":"user","text":"Check the backups"},{"role":"assistant","text":"First part."}"""),
        )
        answerRequest(
            h, 3,
            resumedRows(running = false, """{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"},{"role":"user","text":"Check the backups"},{"role":"assistant","text":"First part."}"""),
        )
        settle()
        assertEquals(2, controller.state.value.turns.size)
        assertFalse(controller.state.value.busy)

        // the bot continues on its own; a first piece arrives before the server's answer about the turn
        h.transport.frame(startOf("rt-1", 90))
        h.transport.frame(delta("rt-1", 91, "joined:1", 0, "Mo"))
        settle()
        answerRequest(
            h, 4,
            resumedRows(
                running = true,
                """{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"},{"role":"user","text":"Check the backups"},{"role":"assistant","text":"First part."},{"role":"user","text":"[Continuing]","display_kind":"auto_continue"}""",
                ""","inflight":{"user":"Check the backups","assistant":"Mo","display_kind":"auto_continue","streaming":true}""",
            ),
        )
        settle()
        var state = controller.state.value
        assertEquals("the turn before writes again: no second bubble of its prompt", listOf("Hi", "Check the backups"), state.turns.map { it.prompt })
        // with the notice row the transcript keeps under it, and the piece that arrived before the answer already streamed onto it
        assertEquals(
            TypedChatTurn("Check the backups", "First part.Mo", TypedChatTurn.Status.Sending, notices = listOf("[Continuing]"), turnId = "joined:1"),
            state.turns.last(),
        )

        // the new part streams onto it
        h.transport.frame(delta("rt-1", 92, "joined:1", 2, "re", segment = 0))
        settle()
        assertEquals("First part.More", controller.state.value.turns.last().reply)

        // the turn ends: the rows fold the notice into the turn, with the whole reply
        h.transport.frame(complete("rt-1", 93))
        settle()
        assertEquals("the rows are read at its end", 4, h.frames("session.resume").size)
        answerRequest(
            h, 5,
            resumedRows(
                running = false,
                """{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"},{"role":"user","text":"Check the backups"},{"role":"assistant","text":"First part."},{"role":"user","text":"[Continuing]","display_kind":"auto_continue"},{"role":"assistant","text":"More"}""",
            ),
        )
        settle()
        state = controller.state.value
        assertFalse(state.busy)
        assertEquals(listOf("Hi", "Check the backups"), state.turns.map { it.prompt })
        assertEquals(TypedChatTurn("Check the backups", "First part.\n\nMore", TypedChatTurn.Status.Complete, notices = listOf("[Continuing]")), state.turns.last())
    }

    // ── BL-09: coming back to a chat costs no transcript, and opening one costs it once ────────────────

    /** An event as Hermes 1.0 stamps it: the session's `replay_epoch` beside its `seq`. */
    private fun stamped(session: String, seq: Long, epoch: String, type: String, payload: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"$type","session_id":"$session","seq":$seq,"replay_epoch":"$epoch","payload":$payload}}"""

    /** The lines logged under `VxTurn` about a resume's answer. */
    private fun resumeLines(): List<String> =
        org.robolectric.shadows.ShadowLog.getLogsForTag("VxTurn").map { it.msg }.filter { it.startsWith("resume ") }

    /**
     * BL-09: a chat was read twice as it opened, once for its rows ([GatewayChatPort.history]) and again by the watcher
     * that joins it, the whole transcript each time (553 KB and 16 s on a long chat). The join asks about the chat
     * without its rows now; with nothing running, nothing is read a second time.
     */
    @Test
    fun `opening a chat asks for one whole transcript`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        val asks = h.frames("session.resume")
        assertEquals("asked about twice: by the watcher and for its rows", 2, asks.size)
        val idle = resumed(running = false, "user" to "Hi", "assistant" to "Hello")
        answerRequest(h, 2, idle)
        answerRequest(h, 3, idle)
        settle()
        assertEquals("the transcript: ${asks.map { it["params"] }}", 1, asks.count(::asksForTranscript))
        assertEquals("and once about the chat, without its rows", 1, asks.count(::leavesTranscriptOut))
        assertEquals(listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete)), controller.state.value.turns)
        assertEquals("nothing more is asked", 2, h.frames("session.resume").size)
    }

    /**
     * BL-09: the same with a turn running as the chat opens. The rows are read once, by the load; the watcher's join
     * finds the turn in them and follows the reply from their end: a piece that streamed meanwhile waited for them.
     */
    @Test
    fun `opening a chat whose turn runs asks for one whole transcript, and follows the reply from the rows`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        assertEquals(2, h.frames("session.resume").size)
        val running = arrayOf("user" to "Hi", "assistant" to "Hello", "user" to "From the Mac")
        // the server appends a piece to its rows before it emits it: this one is in the rows read next
        h.transport.frame(plainDelta("rt-1", 9, "Look"))
        settle()
        answerRequest(h, 3, resumed(running = true, *running, inflightUser = "From the Mac", inflightAssistant = "Look"))
        runCurrent()
        assertEquals(TypedChatTurn("From the Mac", "Look", TypedChatTurn.Status.Sending, turnId = "joined"), controller.state.value.turns.last())
        // a piece streams after the read's answer and before the join's: it waits for the join
        h.transport.frame(plainDelta("rt-1", 10, "ing"))
        settle()
        assertEquals("Look", controller.state.value.turns.last().reply)

        answerRequest(h, 2, deferred(running = true, inflightUser = "From the Mac", inflightAssistant = "Looking"))
        settle()
        assertEquals(
            "the transcript: ${h.frames("session.resume").map { it["params"] }}",
            1,
            h.frames("session.resume").count(::asksForTranscript),
        )
        assertEquals("the join reads nothing more", 2, h.frames("session.resume").size)
        assertEquals(TypedChatTurn("From the Mac", "Looking", TypedChatTurn.Status.Sending, turnId = "joined"), controller.state.value.turns.last())
        assertTrue(controller.state.value.busy)
        // and the reply goes on from there, once
        h.transport.frame(plainDelta("rt-1", 11, " there"))
        settle()
        assertEquals("Looking there", controller.state.value.turns.last().reply)
    }

    /**
     * BL-09: from another chat in the drawer, the same: the stored chat's rows are read once as it opens, and the
     * join that follows asks about the chat without them, finding the turn as the rows just read hold it.
     */
    @Test
    fun `a chat opened from the drawer with its turn running asks for one whole transcript`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, resyncs) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()

        val opening = backgroundScope.async { h.port.openChat("stored-2") }
        runCurrent()
        fun other(answer: String) = answer.replace("rt-1", "rt-2").replace("stored-1", "stored-2")
        answerRequest(h, 3, other(resumed(running = true, "user" to "Later", inflightUser = "Later", inflightAssistant = "Wor")))
        runCurrent()
        assertEquals("the stored chat is read once", listOf(TypedChatTurn("Later", "Wor", TypedChatTurn.Status.Sending, turnId = "joined")), (opening.await() as ChatOpen.Opened).turns)
        // its follower joins it: asked about, without the rows
        runCurrent()
        assertEquals("the first chat's join, this chat's read, its join", 3, h.frames("session.resume").size)
        assertTrue("the join leaves the transcript out: ${h.frames("session.resume").last()}", leavesTranscriptOut(h.frames("session.resume").last()))
        answerRequest(h, 4, other(deferred(running = true, inflightUser = "Later", inflightAssistant = "Wor")))
        settle()
        assertEquals(
            "the transcript: ${h.frames("session.resume").map { it["params"] }}",
            1,
            h.frames("session.resume").count(::asksForTranscript),
        )
        assertEquals("and nothing more is asked", 3, h.frames("session.resume").size)
        assertTrue(resyncs.last().running)
        assertEquals(TypedChatTurn("Later", "Wor", TypedChatTurn.Status.Sending, turnId = "joined"), resyncs.last().turns?.last())
        // and the reply goes on from the rows' end
        h.transport.frame(plainDelta("rt-2", 10, "king"))
        settle()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("joined", "Later", "Wor", own = false), TypedChatUpdate.Delta("king", 3)), watched)
    }

    /**
     * BL-09: the chat's watcher is replaced while its turn still runs. The rows read as the chat opened are the screen's
     * still, and the server has streamed nothing of the reply since: asked about without them, the join shows the turn
     * from those rows and reads nothing. What the new watcher holds meanwhile is in no row (the list the read counted
     * was let go of as the watcher before ended): it goes to the screen after them.
     */
    @Test
    fun `a chat joined again while its turn runs shows it from the rows read as it opened, and reads nothing`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val first = backgroundScope.launch { h.port.watch().collect { } }
        runCurrent()
        val opening = backgroundScope.async { h.port.openChat("stored-1") }
        runCurrent()
        val rows = resumed(running = true, "user" to "From the Mac", inflightUser = "From the Mac", inflightAssistant = "Look")
        answerRequest(h, 3, rows)
        runCurrent()
        answerRequest(h, 2, deferred(running = true, inflightUser = "From the Mac", inflightAssistant = "Look"))
        runCurrent()
        assertEquals(listOf(TypedChatTurn("From the Mac", "Look", TypedChatTurn.Status.Sending, turnId = "joined")), (opening.await() as ChatOpen.Opened).turns)

        // the watcher is replaced: the next joins the chat, asked about without the rows
        first.cancel()
        runCurrent()
        val (watched, resyncs) = following(h)
        runCurrent()
        assertEquals(3, h.frames("session.resume").size)
        assertTrue("without the rows: ${h.frames("session.resume").last()}", leavesTranscriptOut(h.frames("session.resume").last()))
        // the bot thinks meanwhile: held, and in no row read
        h.transport.frame(event("rt-1", 62, "thinking.delta", """{"text":"pondering..."}"""))
        settle()
        answerRequest(h, 4, deferred(running = true, inflightUser = "From the Mac", inflightAssistant = "Look"))
        settle()
        assertEquals("the transcript: ${h.frames("session.resume").map { it["params"] }}", 1, h.frames("session.resume").count(::asksForTranscript))
        assertEquals("and nothing more", 3, h.frames("session.resume").size)
        assertTrue(resyncs.last().running)
        assertEquals(listOf(TypedChatTurn("From the Mac", "Look", TypedChatTurn.Status.Sending, turnId = "joined")), resyncs.last().turns)
        assertEquals(listOf(TypedChatUpdate.TurnStarted("joined", "From the Mac", "Look", own = false), TypedChatUpdate.Waiting("pondering...")), watched)
    }

    /** BL-09: every resume's answer is logged by size beside the turn's line: numbers only. */
    @Test
    fun `every resume's answer is one line of numbers under VxTurn`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        val idle = resumed(running = false, "user" to "Hi", "assistant" to "Hello")
        answerRequest(h, 2, deferred(running = false))
        answerRequest(h, 3, idle)
        settle()
        val lines = resumeLines()
        assertEquals("one line per resume's answer: $lines", 2, lines.size)
        assertTrue(lines.toString(), lines.all { Regex("resume rows=\\d+ size=\\d+ omit=(true|false)").matches(it) })
        val whole = lines.single { it.endsWith("omit=false") }
        val about = lines.single { it.endsWith("omit=true") }
        assertTrue("the transcript's two rows: $whole", whole.startsWith("resume rows=2 "))
        assertTrue("asked about, without its rows: $about", about.startsWith("resume rows=0 "))
    }

    // ── BL-10 r2: the re-attach reads the open chat's own replay verdict ────────────────────────────

    /**
     * BL-10 r2 (a fault of BL-09 seen on a device): the client says `Replayed` for every chat it has a watermark of,
     * and the re-attach acted on the first to come, of whatever chat. Another chat's cut replay beside the open chat's
     * whole one read the open chat's transcript for nothing, whichever answer came first.
     */
    @Test
    fun `another chat's cut replay beside the open chat's whole one reads nothing, in either order`() {
        for (otherFirst in listOf(true, false)) cutBesideWhole(otherFirst)
    }

    private fun cutBesideWhole(otherFirst: Boolean) = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        screenReady(h)
        // the phone has a watermark of another chat too, long gone on the server
        h.watermarks.setSeq("rt-9", 30)
        val wire = droppedAndReplaced(h)
        if (otherFirst) {
            wire.answerReplayOf("rt-9", 30, truncated = true)
            runCurrent()
            wire.answerReplayOf("rt-1", 81, truncated = false)
        } else {
            wire.answerReplayOf("rt-1", 81, truncated = false)
            runCurrent()
            wire.answerReplayOf("rt-9", 30, truncated = true)
        }
        runCurrent()
        assertEquals("the open chat's own replay was whole: its transcript is not read", 0, wire.resumesReadingRows())
        assertEquals("and it is asked about once, without its rows", 1, wire.sent.count { it.contains("\"session.resume\"") })
        wire.answerLatest("session.resume", deferred(running = false))
        settle()
    }

    /** BL-10 r2: the other way round, another chat's whole replay beside the open chat's cut one hid that text was lost. */
    @Test
    fun `the open chat's cut replay beside another's whole one is read once, in either order`() {
        for (otherFirst in listOf(true, false)) cutBesideWholeOther(otherFirst)
    }

    private fun cutBesideWholeOther(otherFirst: Boolean) = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        screenReady(h)
        h.watermarks.setSeq("rt-9", 30)
        val wire = droppedAndReplaced(h)
        if (otherFirst) {
            wire.answerReplayOf("rt-9", 30, truncated = false)
            runCurrent()
            wire.answerReplayOf("rt-1", 81, truncated = true)
        } else {
            wire.answerReplayOf("rt-1", 81, truncated = true)
            runCurrent()
            wire.answerReplayOf("rt-9", 30, truncated = false)
        }
        runCurrent()
        assertEquals("the open chat's replay was cut: its transcript is read, once", 1, wire.resumesReadingRows())
        wire.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        settle()
    }

    /** BL-10 r2: no watermark for the open chat means no verdict: the transcript is read, whatever another chat's says. */
    @Test
    fun `no watermark for the open chat reads its transcript once`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        screenReady(h)
        // the watermark of another chat alone (the open chat's was forgotten, or never kept on this phone)
        h.watermarks.setSeq("rt-9", 30)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        val wire = h.replaced()
        assertTrue("the open chat has no replay to wait for", wire.sent.none { it.contains("\"session.events.since\"") && it.contains("\"rt-1\"") })
        wire.answerReplayOf("rt-9", 30, truncated = false)
        runCurrent()
        assertEquals(1, wire.resumesReadingRows())
        wire.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        settle()
    }

    /**
     * BL-10 r2: a cold start. The screen asks for the chat before the socket is up (NotConnected; it asks again 500 ms
     * after the connection comes, as an open does that found it up at once), and the replays of the watermarked chats
     * are answered first. The re-attach that follows them leaves the chat to that open, which reads it once. Before,
     * the re-attach read it too: twice on every launch where the socket came up after the screen had asked.
     */
    @Test
    fun `a cold start reads the transcript once`() = runTest {
        val h = Harness(this)
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        // the phone has been up for a while, as at any launch after the first
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(60))
        // the watermarks of the last connection, as the phone keeps them
        h.watermarks.setEpoch("e2")
        h.watermarks.setSeq("rt-1", 80)
        h.watermarks.setSeq("rt-9", 30)
        val controller = TypedChatController(h.port, backgroundScope)
        h.client.start()
        runCurrent()
        controller.loadHistory()
        runCurrent()
        assertTrue("the launch's open waits for the connection", controller.state.value.loadingChat)
        assertTrue(h.frames("session.resume").isEmpty())

        // the socket comes up shortly after the screen asked
        advanceTimeBy(300)
        h.transport.frame(TestFrames.gatewayReady("e2"))
        runCurrent()
        h.answerLatest("client.capabilities", """{"server_requests":[]}""")
        runCurrent()
        h.transport.answerReplayOf("rt-1", 81, truncated = false)
        h.transport.answerReplayOf("rt-9", 31, truncated = false)
        runCurrent()
        assertEquals("the replays are over, and the re-attach leaves the chat to the open that waited", 0, h.frames("session.resume").count(::asksForTranscript))

        advanceTimeBy(500)
        runCurrent()
        assertEquals("the open's own read", 1, h.frames("session.resume").count(::asksForTranscript))
        answerResume(h, whole = true, resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        // the follower's join asks about the chat, without its rows
        answerResume(h, whole = false, deferred(running = false))
        settle()
        assertEquals("and no second one", 1, h.frames("session.resume").count(::asksForTranscript))
        assertEquals("the open's read and the join's ask", 2, h.frames("session.resume").size)
        assertEquals(listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete)), controller.state.value.turns)
        h.client.stop()
        runCurrent()
    }

    /** BL-10 r2: a second connection's verdicts are its own: a replay it did not answer is no whole replay. */
    @Test
    fun `a second connection does not reuse the first one's verdict`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        screenReady(h)
        val wire = droppedAndReplaced(h)
        wire.answerReplayOf("rt-1", 81, truncated = false)
        runCurrent()
        assertEquals("the first connection: the open chat's replay was whole, nothing is read", 0, wire.resumesReadingRows())
        wire.answerLatest("session.resume", deferred(running = false))
        settle()

        // the socket drops again; this time the server no longer holds the chat's events and refuses the replay
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        val again = h.replaced()
        again.frame(TestFrames.respondErrorTo(again.sent.last { it.contains("\"session.events.since\"") }, 4001, "not_found"))
        runCurrent()
        assertEquals("no verdict on this connection: the transcript is read", 1, again.resumesReadingRows())
        again.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        settle()
    }

    /**
     * BL-10: the rows are made under the port's settlement lock, before the follower's join can be answered. With the
     * port's compute held back, the join waits for the rows, so the screen has them before any of the join's updates
     * can reach it (before, the join was answered first, and its turn's start was dropped by a screen still loading).
     */
    @Test
    fun `a chat's rows are made before its follower can join it`() = runTest {
        val held = HeldCompute()
        val h = Harness(this, compute = held)
        h.start()
        val (watched, _) = following(h)
        val opened = backgroundScope.async { h.port.openChat("stored-1") }
        runCurrent()
        assertEquals(1, h.frames("session.resume").size)
        h.answerLatest("session.resume", resumed(running = true, "user" to "Hi", inflightUser = "Hi", inflightAssistant = "Wor"))
        runCurrent()
        assertFalse("the rows are still being made", opened.isCompleted)
        assertEquals("the join waits for them: the chat is asked about once", 1, h.frames("session.resume").size)

        held.run()
        runCurrent()
        assertEquals("then the follower joins, asked without the rows", 2, h.frames("session.resume").size)
        assertTrue(leavesTranscriptOut(h.frames("session.resume").last()))
        assertEquals(ChatOpen.Opened(listOf(TypedChatTurn("Hi", "Wor", TypedChatTurn.Status.Sending, turnId = "joined"))), opened.await())
        h.answerLatest("session.resume", deferred(running = true, inflightUser = "Hi", inflightAssistant = "Wor"))
        // the join's own rows are made on compute too
        repeat(3) {
            runCurrent()
            held.run()
        }
        settle()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("joined", "Hi", "Wor", own = false)), watched)
        h.client.stop()
        runCurrent()
    }

    /**
     * BL-10: a resume the server could not answer now is asked again after a wait. The wait is outside the settlement
     * lock, so nothing that needs the chat settled waits for it; and an open that lost meanwhile asks no more.
     */
    @Test
    fun `an open that waits to ask the server again holds nothing, and asks no more once it lost`() = wired { h ->
        val refused = backgroundScope.async { h.port.openChat("stored-1") }
        runCurrent()
        h.transport.refuseLatest("session.resume", 4001, "runtime_draining", """{"reason":"runtime_draining"}""")
        runCurrent()
        assertFalse("the open waits for its second ask", refused.isCompleted)
        assertEquals(1, h.frames("session.resume").size)

        // the screen leaves the chat for a new one meanwhile: the record is forgotten at once, not after the wait
        h.port.leaveChat()
        val forgotten = backgroundScope.async { h.port.forgetSession() }
        runCurrent()
        assertTrue("nothing waits for the open's wait", forgotten.isCompleted)
        assertNull(h.sessions.own())

        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals("asked once: the open that lost asks no more", 1, h.frames("session.resume").size)
        assertEquals(ChatOpen.Failed(null), refused.await())
    }

    // ── BL-08: a chat opened before the connection is up ───────────────────────────────────────────

    /** Answers the newest `session.resume` that asks for the transcript ([whole]) or leaves it out, as the server does. */
    private fun answerResume(h: Harness, whole: Boolean, result: String) {
        val wire = h.transport.sent.last { it.contains("\"session.resume\"") && asksForTranscript(Json.parseToJsonElement(it).jsonObject) == whole }
        h.transport.frame(TestFrames.respondTo(wire, result))
    }

    /**
     * BL-10: two chats are opened quickly. The first is resumed first, and its answer arrives when the second is already
     * the wanted one: it writes nothing (no record, no stored chat on screen, nothing for the watcher), and the second
     * chat's answer makes that chat the current one, with its watcher and the transcript read for it.
     */
    @Test
    fun `of two opens, the answer that lost writes nothing, and the second chat is the one on the port`() = wired { h ->
        val (watched, _) = following(h)
        val first = backgroundScope.async { h.port.openChat("stored-1") }
        runCurrent()
        fun sessionOf(frame: JsonObject): String? = frame["params"]!!.jsonObject["session_id"]?.jsonPrimitive?.content
        assertEquals("the first chat is resumed first", listOf("stored-1"), h.frames("session.resume").map(::sessionOf))
        val second = backgroundScope.async { h.port.openChat("stored-2") }
        runCurrent()
        assertEquals("the second waits for the first's answer", 1, h.frames("session.resume").size)

        // the first's answer arrives now, with the second already wanted
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        assertEquals(ChatOpen.Failed(null), first.await())
        assertNull("no record of it is kept", h.sessions.own())
        assertNull("it is not the chat on screen", h.port.openStoredChat.value)
        assertEquals("and the watcher is told nothing of it", emptyList<TypedChatUpdate>(), watched)

        // the second is resumed, and its answer makes it the current chat
        fun other(answer: String) = answer.replace("rt-1", "rt-2").replace("stored-1", "stored-2")
        h.answerLatest("session.resume", other(resumed(running = true, "user" to "Later", inflightUser = "Later", inflightAssistant = "Wor")))
        runCurrent()
        assertEquals(ChatOpen.Opened(listOf(TypedChatTurn("Later", "Wor", TypedChatTurn.Status.Sending, turnId = "joined"))), second.await())
        assertEquals(SessionStore.OwnSession(storedSessionId = "stored-2", runtimeSessionId = "rt-2", mintedShell = false), h.sessions.own())
        assertEquals("stored-2", h.port.openStoredChat.value)
        // its follower joins it, asked about without the rows, and finds its running turn in the rows read as it opened:
        // the transcript kept is the second chat's, not the one that lost
        runCurrent()
        val join = h.frames("session.resume").last()
        assertEquals("stored-2", sessionOf(join))
        assertTrue("asked without the rows: $join", leavesTranscriptOut(join))
        h.answerLatest("session.resume", other(deferred(running = true, inflightUser = "Later", inflightAssistant = "Wor")))
        settle()
        assertEquals(
            "two transcripts asked: the first chat's, lost, and the second's; its join reads nothing more: ${h.frames("session.resume").map(::sessionOf)}",
            listOf("stored-1", "stored-2"),
            h.frames("session.resume").filter(::asksForTranscript).map(::sessionOf),
        )
        assertEquals("and nothing is asked after the join", 3, h.frames("session.resume").size)
        assertEquals(listOf(TypedChatUpdate.TurnStarted("joined", "Later", "Wor", own = false)), watched)
    }

    /**
     * BL-08: an open with no connection waits for it. New chat meanwhile drops it: when the socket comes up, the chat is
     * neither read nor joined, and no chat is current.
     */
    @Test
    fun `an open that waits for the connection is dropped by New chat`() = runTest {
        val h = Harness(this)
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        h.client.start()
        runCurrent()
        controller.loadHistory()
        runCurrent()
        assertTrue("the launch's open waits", controller.state.value.loadingChat)
        assertTrue("nothing is asked without a socket", h.frames("session.resume").isEmpty())

        controller.newChat()
        runCurrent()
        assertNull("the record is gone", h.sessions.own())
        advanceTimeBy(16_000L)
        h.transport.frame(TestFrames.gatewayReady("e2"))
        runCurrent()
        h.answerLatest("client.capabilities", """{"server_requests":[]}""")
        settle()
        assertTrue("the socket is up", h.client.status.value is com.karga.android.net.TransportStatus.Online)
        assertTrue("nothing of the chat is asked: neither its rows nor its join: ${h.transport.sent.map { it.take(60) }}", h.frames("session.resume").isEmpty())
        assertEquals(emptyList<TypedChatTurn>(), controller.state.value.turns)
        assertFalse(controller.state.value.loadingChat)
        h.client.stop()
        runCurrent()
    }

    /**
     * BL-08, the probe: the app starts with the socket down (Tailscale waking), and it comes up after the 15 s the
     * launch's read used to wait. The chat is read once it is up, and the screen showed placeholders until then, never
     * the greeting of a chat that has a record.
     */
    @Test
    fun `a launch with the socket up after 16 s shows the stored chat`() = runTest {
        val h = Harness(this)
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        // the socket is not up: the client is connecting, and no `gateway.ready` came
        h.client.start()
        runCurrent()
        controller.loadHistory()
        runCurrent()
        assertTrue("placeholders while it waits for the connection", controller.state.value.loadingChat)
        advanceTimeBy(16_000L)
        runCurrent()
        assertTrue("still placeholders, not the greeting, past the 15 s", controller.state.value.loadingChat)
        assertTrue("nothing was asked", h.frames("session.resume").isEmpty())

        h.transport.frame(TestFrames.gatewayReady("e2"))
        runCurrent()
        // the capabilities are answered by name: the chat is already being asked for beside them
        h.answerLatest("client.capabilities", """{"server_requests":[]}""")
        runCurrent()
        assertTrue("the socket is up", h.client.status.value is com.karga.android.net.TransportStatus.Online)
        // the chat is read now, once the connection is up: the transcript is asked for (the follower's join asks
        // about the chat beside it, without the rows)
        assertTrue("the transcript is asked for: ${h.transport.sent.map { it.take(60) }}", h.frames("session.resume").any(::asksForTranscript))
        answerResume(h, whole = true, resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        answerResume(h, whole = false, deferred(running = false))
        settle()
        assertEquals(listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete)), controller.state.value.turns)
        assertFalse(controller.state.value.loadingChat)
        assertEquals("read once", 1, h.frames("session.resume").count(::asksForTranscript))
        h.client.stop()
        runCurrent()
    }

    /**
     * BL-08: the screen holds nothing of the chat (the launch's read was refused, so the chat is the greeting), and the
     * socket comes back with a whole replay. The re-attach used to trust the replay and leave the transcript out, so the
     * chat stayed blank; it is read while the screen holds none of it.
     */
    @Test
    fun `a reconnect with nothing of the chat on screen reads the transcript`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        val (_, resyncs) = following(h)
        controller.loadHistory()
        settle()
        // the server refuses the launch's resume: the screen is the greeting, with no row of the chat
        h.transport.refuseLatest("session.resume", 4001, "invalid_params", """{"reason":"invalid_params"}""")
        runCurrent()
        h.answerLatest("session.resume", deferred(running = false))
        settle()
        assertTrue(controller.state.value.turns.isEmpty())
        assertFalse(controller.state.value.loadingChat)

        h.watermarks.setSeq("rt-1", 70)
        val wire = droppedAndReplaced(h)
        wire.answerLatest("session.events.since", TestFrames.eventsSinceResult("e2", latestSeq = 80, truncated = false))
        runCurrent()
        val asked = wire.sent.first { it.contains("\"session.resume\"") }
        assertTrue("the transcript is read: the screen holds none of it: $asked", asksForTranscript(Json.parseToJsonElement(asked).jsonObject))
        wire.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        settle()
        assertEquals(listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete)), resyncs.last().turns)
        assertEquals("and the screen shows them", listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete)), controller.state.value.turns)
    }

    /** BL-08: the same on a return to the app with the socket it had: nothing runs, and the screen holds no row of the chat. */
    @Test
    fun `back in the app with nothing of the chat on screen, the transcript is read`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        val (_, resyncs) = following(h)
        controller.loadHistory()
        settle()
        h.transport.refuseLatest("session.resume", 4001, "invalid_params", """{"reason":"invalid_params"}""")
        runCurrent()
        h.answerLatest("session.resume", deferred(running = false))
        settle()
        assertTrue(controller.state.value.turns.isEmpty())
        assertEquals("the launch's read, refused, is the only one that asked for the transcript", 1, h.frames("session.resume").count(::asksForTranscript))

        val before = h.frames("session.resume").size
        returning(h)
        runCurrent()
        h.answerLatest("session.resume", deferred(running = false))
        runCurrent()
        assertEquals("asked about once, then read", before + 2, h.frames("session.resume").size)
        assertTrue("the transcript is read: the screen holds none of it", asksForTranscript(h.frames("session.resume").last()))
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        settle()
        assertEquals(listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete)), resyncs.last().turns)
        assertEquals(listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete)), controller.state.value.turns)
    }

    /**
     * BL-09: the socket dropped and the phone built a new client. Hermes 1.0 answers `session.events.since` as
     * truncated, with no event, unless it is asked under the session's own epoch, which the phone learns from its live
     * frames: every reconnect read as one that lost events, and the whole chat was read again. Asked under the epoch,
     * the replay is whole, carrying the [missed] events up to [latestSeq]. The reconnect is as the harness makes it
     * (karga #23): the chat on screen, a turn of the phone's own running, the first follower's join answered.
     */
    private suspend fun TestScope.wholeReplay(h: Harness, missed: String, latestSeq: Long): ScriptedTransport {
        // a frame of the session says which epoch its seq counts in: the turn's title, stamped after its first piece
        h.transport.frame(stamped("rt-1", 82, "p1", "session.title", """{"title":"Desert"}"""))
        settle()
        // the phone was away a while, and its return built a new client
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        val wire = h.replaced()
        val since = wire.sent.single { it.contains("session.events.since") }
        assertTrue("asked under the epoch the seq counts in: $since", since.contains("\"replay_epoch\":\"p1\""))
        assertTrue(since.contains("\"last_seen\":82"))
        wire.answerLatest("session.events.since", TestFrames.eventsSinceResult("p1", latestSeq = latestSeq, truncated = false, eventsJson = missed))
        runCurrent()
        val asked = wire.sent.first { it.contains("\"session.resume\"") }
        assertTrue("the transcript is left out: $asked", leavesTranscriptOut(asked))
        wire.answerLatest("session.resume", deferred(running = true, inflightUser = "Look this up", inflightAssistant = "Hello there"))
        settle()
        return wire
    }

    /** The phone's turn on the first socket, as [ownTurnStarted] leaves it, with the harness following the chat for the resyncs. */
    private suspend fun TestScope.ownTurnFollowed(h: Harness): Pair<MutableList<TypedChatUpdate>, MutableList<ChatResync>> {
        val own = ownTurnStarted(h)
        val (_, resyncs) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        return own to resyncs
    }

    /** karga #23, on Hermes 1.0 (BL-09): a reconnect that missed nothing is asked for under the session's epoch, and the chat is asked about without its transcript. */
    @Test
    fun `a reconnect that missed nothing sends the session's epoch, and asks about the chat without the transcript`() = wired(authority = true) { h ->
        val (own, resyncs) = ownTurnFollowed(h)
        wholeReplay(h, missed = "[]", latestSeq = 82)
        assertEquals("nothing is said twice", listOf(TypedChatUpdate.TurnStarted("t80", "", "", own = true), TypedChatUpdate.Delta("Hello")), own)
        assertNull("the screen's turns are left as they are", resyncs.last().turns)
        assertTrue(resyncs.last().running)
    }

    /** BL-09: the same when a few events were missed: the replay is whole, and brings them. */
    @Test
    fun `a reconnect that missed a few events sends the session's epoch, gets them whole, and asks about the chat without the transcript`() = wired(authority = true) { h ->
        val (own, resyncs) = ownTurnFollowed(h)
        wholeReplay(h, missed = "[" + params(plainDelta("rt-1", 83, " there")) + "]", latestSeq = 83)
        assertEquals("the missed piece arrives once", listOf(TypedChatUpdate.TurnStarted("t80", "", "", own = true), TypedChatUpdate.Delta("Hello"), TypedChatUpdate.Delta(" there")), own)
        assertNull("the screen's turns are left as they are", resyncs.last().turns)
    }

    /**
     * BL-09: the session's epoch changed on the server (it was evicted and built again: its numbering starts over),
     * so the replay under the old epoch is cut, and the chat is read once, whole. What the session streams from there
     * counts in the new epoch: an event is not taken for one the router passed already under the old numbering.
     */
    @Test
    fun `a session whose epoch changed reads the chat once, and its events count from the new epoch`() = wired(authority = true) { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, resyncs) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        // the router passed the session up to seq 80, under its epoch then
        h.transport.frame(stamped("rt-1", 80, "p1", "session.title", """{"title":"Desert"}"""))
        settle()
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        val wire = h.replaced()
        val since = wire.sent.single { it.contains("session.events.since") }
        assertTrue("asked under the epoch the seq counts in: $since", since.contains("\"replay_epoch\":\"p1\""))
        assertTrue(since.contains("\"last_seen\":80"))
        // the server's answer: the session counts in another epoch now, so nothing can be replayed
        wire.answerLatest("session.events.since", TestFrames.eventsSinceResult("p2", latestSeq = 2, truncated = true))
        runCurrent()
        val asked = wire.sent.first { it.contains("\"session.resume\"") }
        assertFalse("a cut replay: the transcript is read: $asked", leavesTranscriptOut(asked))
        wire.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        settle()
        assertFalse(resyncs.last().running)

        // a turn starts: seq 3, counted in the new epoch. Under the old numbering the router passed 80 already
        wire.frame(stamped("rt-1", 3, "p2", "message.start", """{"turn_id":"t3"}"""))
        settle()
        assertEquals("asked whose turn it is, under the new epoch", 2, wire.sent.count { it.contains("\"session.resume\"") })
        wire.answerLatest("session.resume", resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"))
        settle()
        assertEquals(TypedChatUpdate.TurnStarted("t3", "From the Mac", "", own = false), watched.last())
    }

    // ── BL-16: the next question of a set after a reconnect ─────────────────────────────────────

    /** A clarify set Hermes asks on the open chat's session: two questions under one request id; [answers] as a replay lists the locks. */
    private fun clarifySet(srq: String, answers: String? = null) =
        "{\"jsonrpc\":\"2.0\",\"id\":\"$srq\",\"method\":\"clarify\",\"params\":{\"session_id\":\"rt-1\"," +
            (answers?.let { "\"answers\":$it," } ?: "") +
            "\"questions\":[{\"qid\":\"q1\",\"question\":\"Which colour?\",\"choices\":[\"Blue\",\"Green\"]},{\"qid\":\"q2\",\"question\":\"Where to save it?\",\"choices\":null}]}}"

    private fun firstQuestion(position: Int) = TurnQuestion("srq-91", "Which colour?", listOf("Blue", "Green"), position = position, total = 2)

    private fun secondQuestion(position: Int) = TurnQuestion("srq-91", "Where to save it?", emptyList(), position = position, total = 2)

    /** The request the answer lists as still open, beside any others: the entry whole, as `open_requests` carries it. */
    private fun String.lists(entry: String): String = removeSuffix("}") + ""","open_requests":[$entry]}"""

    /** The answer says the server waits for nothing: `open_requests` is there, and empty. */
    private fun String.listsNothing(): String = removeSuffix("}") + ""","open_requests":[]}"""

    /** The approval [srq] as `open_requests` carries it, in the contract's shape. */
    private fun approvalEntry(srq: String, approvalId: String): String {
        val params = approvalAsked(srq, approvalId).substringAfter("\"params\":").removeSuffix("}")
        return """{"id":"$srq","method":"approval","params":$params}"""
    }

    private fun clarifyEntry(srq: String, answers: String? = null): String {
        val params = clarifySet(srq, answers).substringAfter("\"params\":").removeSuffix("}")
        return """{"id":"$srq","method":"clarify","params":$params}"""
    }

    /** Another device's turn, joined from the server's rows, with a set of two questions asked in it: the card shows the first. */
    private suspend fun TestScope.setAskedOnJoinedTurn(h: Harness): MutableList<TypedChatUpdate> {
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        h.answerLatest("session.resume", deferred(running = true, inflightUser = "From the Mac"))
        runCurrent()
        h.answerLatest("session.resume", resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"))
        settle()
        h.transport.frame(clarifySet("srq-91"))
        settle()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("joined", "From the Mac", "", own = false), TypedChatUpdate.QuestionAsked(firstQuestion(1))), watched)
        return watched
    }

    /** The `question_id` of the newest `clarify.lock` the phone sent. */
    private fun Harness.lockedQuestion(): String? =
        (laterTransport ?: transport).sent.last { it.contains("\"clarify.lock\"") }.let { Json.parseToJsonElement(it).jsonObject["params"]!!.jsonObject["question_id"]!!.jsonPrimitive.content }

    /**
     * BL-16, the probe: a set asked in a turn the phone joined. The first answer locked, and the second question was
     * sent to the phone's own send, which a joined turn does not have: it never showed, and the bot waited for its timeout.
     */
    @Test
    fun `two questions asked on a joined turn are both asked`() = wired { h ->
        val watched = setAskedOnJoinedTurn(h)

        assertTrue(h.port.answerQuestion("srq-91", "Blue"))
        runCurrent()
        assertEquals("q1", h.lockedQuestion())
        h.answerLatest("clarify.lock", """{"status":"ok"}""")
        settle()
        assertEquals("the second question takes the card's place on the turn that asks it", TypedChatUpdate.QuestionAsked(secondQuestion(2)), watched.last())

        assertTrue(h.port.answerQuestion("srq-91", "Documents"))
        runCurrent()
        assertEquals("q2", h.lockedQuestion())
        h.answerLatest("clarify.lock", """{"status":"ok"}""")
        settle()
        assertEquals("each question once", 2, watched.count { it is TypedChatUpdate.QuestionAsked })
    }

    /**
     * BL-16: a set is asked live, then the socket drops, and the first question is answered on the Mac meanwhile. The
     * request comes back listed with its locked answers: the card goes on at the first question without one, not at the
     * one answered already.
     */
    @Test
    fun `after a reconnect in the middle of a set the card goes on at the first question without an answer`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (_, resyncs) = following(h)
        h.answerLatest("session.resume", deferred(running = true, inflightUser = "From the Mac"))
        runCurrent()
        h.answerLatest("session.resume", resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"))
        settle()
        h.transport.frame(clarifySet("srq-91"))
        settle()

        // the socket drops; the new client's catch-up lists the request with the first answer locked
        h.watermarks.setSeq("rt-1", 80)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        val wire = h.replaced()
        wire.answerLatest(
            "session.events.since",
            TestFrames.eventsSinceResult("e2", latestSeq = 81, truncated = false, openRequestsJson = "[${clarifyEntry("srq-91", answers = """{"q1":"Green"}""")}]"),
        )
        runCurrent()
        wire.answerLatest("session.resume", deferred(running = true, inflightUser = "From the Mac").lists(clarifyEntry("srq-91", answers = """{"q1":"Green"}""")))
        settle()
        assertEquals(listOf(TypedChatUpdate.QuestionAsked(secondQuestion(2))), resyncs.last().waiting)
    }

    /** BL-16: the wait ended while the card was up: the card comes down, on a joined turn too, and nothing is answered. */
    @Test
    fun `a lock that expired takes the card down on a joined turn`() = wired { h ->
        val watched = setAskedOnJoinedTurn(h)

        assertTrue(h.port.answerQuestion("srq-91", "Blue"))
        runCurrent()
        h.answerLatest("clarify.lock", """{"status":"expired"}""")
        settle()
        assertEquals(TypedChatUpdate.Withdrawn("srq-91"), watched.last())
        assertFalse("the card is gone: its answer is not taken", h.port.answerQuestion("srq-91", "Green"))
        assertEquals("and no lock went out for it", 1, h.transport.sent.count { it.contains("\"clarify.lock\"") })
    }

    // ── BL-03: what waits is on screen however the phone came to the chat ────────────────────────

    /**
     * BL-03: a card after a cold open and after a reconnect, once, on the running turn, with the newest answer's list
     * (the join's, not the transcript read before it), and answered once.
     */
    @Test
    fun `a card is on the running turn once after a cold open and once after a reconnect`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        // the join's ask went out first (id 2), the launch's read of the rows second (id 3); the newest list is the
        // join's, and it alone lists the request: the transcript read before it knew nothing of it
        answerRequest(h, 3, resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"))
        runCurrent()
        answerRequest(h, 2, withOpenRequests(deferred(running = true, inflightUser = "From the Mac"), "srq-71", "apr-71"))
        settle()
        assertEquals("the card is on the running turn", approvalOf("srq-71").approval, controller.state.value.turns.last().approval)
        assertEquals("From the Mac", controller.state.value.turns.last().prompt)
        assertTrue(controller.state.value.busy)

        // the socket drops and comes back: the catch-up and the re-attach list it again
        h.watermarks.setSeq("rt-1", 70)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        val wire = h.replaced()
        wire.answerLatest(
            "session.events.since",
            TestFrames.eventsSinceResult("e2", latestSeq = 70, truncated = false, openRequestsJson = "[${approvalEntry("srq-71", "apr-71")}]"),
        )
        runCurrent()
        wire.answerLatest("session.resume", deferred(running = true, inflightUser = "From the Mac").lists(approvalEntry("srq-71", "apr-71")))
        settle()
        assertEquals(approvalOf("srq-71").approval, controller.state.value.turns.last().approval)
        assertTrue(controller.state.value.busy)
        assertTrue(h.port.answer("srq-71", TurnApprovalAnswer.Once))
        settle()
        assertEquals("answered once, on the socket of the moment", 1, wire.sent.count { it.contains("\"approval.respond\"") })
    }

    /**
     * BL-54: an answer made before the bot asked arrives after the question did. It lists nothing, and says nothing about
     * a request that is newer than itself.
     */
    @Test
    fun `an older answer that lists nothing leaves the card asked meanwhile`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        answerRequest(h, 3, resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"))
        runCurrent()
        // asked while the join's answer is on its way
        h.transport.frame(approvalAsked("srq-71", "apr-71"))
        runCurrent()
        answerRequest(h, 2, deferred(running = true, inflightUser = "From the Mac").listsNothing())
        settle()
        assertEquals("the card is on the running turn", approvalOf("srq-71").approval, controller.state.value.turns.last().approval)
        assertTrue(h.port.answer("srq-71", TurnApprovalAnswer.Once))
    }

    /** BL-68: the card stands on the chat's rows before the join is over: a tap in that moment is taken. */
    @Test
    fun `an approval answered while the chat is still being joined is sent`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        answerRequest(h, 3, withOpenRequests(resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"), "srq-71", "apr-71"))
        settle()
        assertEquals("the card came with the chat", approvalOf("srq-71").approval, controller.state.value.turns.last().approval)
        assertTrue("the tap is taken", h.port.answer("srq-71", TurnApprovalAnswer.Once))
        settle()
        assertEquals(1, h.transport.sent.count { it.contains("\"approval.respond\"") })
    }

    /**
     * BL-03: an approval the phone knew, answered on the Mac while the socket was down. The re-attach's answer does
     * not list it: the card leaves, as a `request.cancel` makes it leave, and nothing waits for it on the phone.
     */
    @Test
    fun `a request the server no longer lists is withdrawn as a request cancel withdraws it`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        h.answerLatest("session.resume", withOpenRequests(deferred(running = true, inflightUser = "From the Mac"), "srq-71", "apr-71"))
        runCurrent()
        h.answerLatest(
            "session.resume",
            withOpenRequests(resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"), "srq-71", "apr-71"),
        )
        settle()
        assertEquals(approvalOf("srq-71"), watched.last())

        h.watermarks.setSeq("rt-1", 70)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        val wire = h.replaced()
        // the new client learns the request from its catch-up, and the re-attach's answer no longer lists it
        wire.answerLatest(
            "session.events.since",
            TestFrames.eventsSinceResult("e2", latestSeq = 70, truncated = false, openRequestsJson = "[${approvalEntry("srq-71", "apr-71")}]"),
        )
        runCurrent()
        wire.answerLatest("session.resume", deferred(running = true, inflightUser = "From the Mac").listsNothing())
        settle()
        assertEquals(TypedChatUpdate.Withdrawn("srq-71"), watched.last())
        assertTrue("nothing waits for it on the phone", h.clients.value!!.openPrompts().none { it.srqId == "srq-71" })
        assertFalse("and nothing can be answered", h.port.answer("srq-71", TurnApprovalAnswer.Once))
    }

    /** BL-03: a request Hermes asks while the resume is on its way is not in its answer, and is kept: the answer is older than the ask. */
    @Test
    fun `a request asked while the resume was on its way stays`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, _) = following(h)
        h.answerLatest("session.resume", withOpenRequests(deferred(running = true, inflightUser = "From the Mac"), "srq-71", "apr-71"))
        runCurrent()
        h.answerLatest(
            "session.resume",
            withOpenRequests(resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"), "srq-71", "apr-71"),
        )
        settle()
        assertEquals(approvalOf("srq-71"), watched.last())

        h.watermarks.setSeq("rt-1", 70)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        val wire = h.replaced()
        wire.answerLatest(
            "session.events.since",
            TestFrames.eventsSinceResult("e2", latestSeq = 70, truncated = false, openRequestsJson = "[${approvalEntry("srq-71", "apr-71")}]"),
        )
        runCurrent()
        assertEquals("the re-attach's ask is out", 1, wire.sent.count { it.contains("\"session.resume\"") })
        // Hermes asks another approval while that answer is on its way
        wire.frame(approvalAsked("srq-72", "apr-72"))
        runCurrent()
        // the answer was made before that ask: it lists the first alone
        wire.answerLatest("session.resume", deferred(running = true, inflightUser = "From the Mac").lists(approvalEntry("srq-71", "apr-71")))
        settle()
        assertEquals(listOf(approvalOf("srq-71"), approvalOf("srq-72")), watched.filter { it is TypedChatUpdate.ApprovalAsked })
        assertTrue("no card is withdrawn", watched.none { it is TypedChatUpdate.Withdrawn })
        assertTrue("and the new one is answered", h.port.answer("srq-72", TurnApprovalAnswer.Once))
    }

    // ── BL-04: a chat opened while the bot works ──────────────────────────────────────────────────

    /** `session.resume`'s answer as karga-core gives it for a chat that runs with no admission of its own: `running`, no `inflight`. */
    private fun runningNameless() =
        """{"session_id":"rt-1","stored_session_id":"stored-1","message_count":2,"messages":[],"hydrating":false,"running":true,"info":{}}"""

    /**
     * BL-04: a chat that runs with no turn named (`running: true`, no `inflight`: karga-core guesses nothing) is shown
     * as running, with the working line and Stop, and its end reads the rows as for any turn the phone did not start.
     */
    @Test
    fun `a chat that runs with no turn named shows a running turn of unknown prompt`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        answerRequest(h, 3, resumedRows(running = true, """{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"}"""))
        answerRequest(h, 2, runningNameless())
        settle()
        val state = controller.state.value
        assertTrue("the working line and Stop", state.busy)
        assertEquals("a running turn, its prompt not known", listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete), TypedChatTurn("", "", TypedChatTurn.Status.Sending, turnId = "joined")), state.turns)

        // the turn ends: the rows are read for what it said, as after any turn the phone did not start
        val asked = h.frames("session.resume").size
        h.transport.frame(complete("rt-1", 30))
        settle()
        assertEquals("the rows are read at its end", asked + 1, h.frames("session.resume").size)
        answerRequest(h, 4, resumedRows(running = false, """{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"},{"role":"assistant","text":"Done"}"""))
        settle()
        assertFalse(controller.state.value.busy)
    }

    /** `session.resume`'s answer as Hermes 1.0 gives it: the session's `replay_epoch` and its newest `seq` beside the rest. */
    private fun stamped(answer: String, epoch: String, last: Long): String =
        answer.removeSuffix("}") + ",\"replay_epoch\":\"$epoch\",\"last_sequence\":$last}"

    /** A piece of the running turn's reply, as Hermes 1.0 stamps it live: the epoch beside the seq, the segment and offset in the payload. */
    private fun piece(session: String, seq: Long, epoch: String, segment: Int, offset: Int, text: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"$session","seq":$seq,"replay_epoch":"$epoch",""" +
            """"payload":{"offset":$offset,"segment":$segment,"text":"$text","turn_id":"t9"}}}"""

    /**
     * BL-04: the turn's events as the ring holds them, oldest first, from its start: a tool call, then the commentary
     * (segment 0), its seal, and the answer (segment 1). [upTo] is the last seq the ring holds.
     */
    private fun turnEvents(upTo: Long): String {
        val all = listOf(
            """{"type":"message.start","session_id":"rt-1","seq":90,"payload":{"turn_id":"t9"}}""",
            """{"type":"tool.start","session_id":"rt-1","seq":91,"payload":{"tool_id":"tc1","name":"bash","context":"df -h"}}""",
            """{"type":"tool.complete","session_id":"rt-1","seq":92,"payload":{"tool_id":"tc1","name":"bash","duration_s":1.5,"result":"ok"}}""",
            params(piece("rt-1", 93, "p1", 0, 0, "Let me ")),
            params(piece("rt-1", 94, "p1", 0, 7, "check.")),
            """{"type":"message.interim","session_id":"rt-1","seq":95,"payload":{"text":"Let me check.","already_streamed":true,"turn_id":"t9","segment":0}}""",
            params(piece("rt-1", 96, "p1", 1, 0, "The backups")),
            params(piece("rt-1", 97, "p1", 1, 11, " are")),
            params(piece("rt-1", 98, "p1", 1, 15, " fine")),
            params(piece("rt-1", 99, "p1", 1, 20, ".")),
            params(piece("rt-1", 100, "p1", 1, 21, "!")),
        )
        return all.filter { it.substringAfter("\"seq\":").substringBefore(',').toLong() <= upTo }.joinToString(",", "[", "]")
    }

    /** The rows of the running turn as Hermes files them by seq 98: its prompt's row, the commentary, and the tool's row after it. */
    private val runningRows =
        """{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"},{"role":"user","text":"From the Mac"},""" +
            """{"role":"assistant","text":"Let me check."},{"role":"tool","name":"bash","tool_call_id":"tc1","content":"ok"}"""

    /** A cold open mid-turn on Hermes 1.0: the launch's rows (id 3) are answered, then the join's ask (id 2), both stamped; the join asks for the turn's events. */
    private suspend fun TestScope.openedMidTurn(h: Harness): TypedChatController {
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        answerRequest(h, 3, stamped(resumedRows(running = true, runningRows, ""","inflight":{"user":"From the Mac","assistant":"","streaming":true}"""), epoch = "p1", last = 98))
        runCurrent()
        // the bot goes on writing while the join's ask waits: held
        h.transport.frame(piece("rt-1", 99, "p1", 1, 20, "."))
        settle()
        answerRequest(h, 2, stamped(deferred(running = true, inflightUser = "From the Mac"), epoch = "p1", last = 99))
        runCurrent()
        assertEquals("the turn's events are asked for once, under its epoch, from well behind its start", 1, h.frames("session.events.since").size)
        val asked = h.frames("session.events.since").single()["params"]!!.jsonObject
        assertEquals("rt-1", asked["session_id"]!!.jsonPrimitive.content)
        assertEquals("the session's epoch", "p1", asked["replay_epoch"]!!.jsonPrimitive.content)
        assertEquals(0L, asked["last_seen"]!!.jsonPrimitive.content.toLong())
        return controller
    }

    /**
     * BL-04: a cold open mid-turn. `inflight.assistant` is empty on Hermes 1.0, and the rows hold only what Hermes
     * filed so far: the reply showed from the rows' end and the first piece on, its first words missing. The turn is
     * rebuilt from its events, from the first word, across its segments and with its tool, and the pieces that streamed
     * meanwhile are neither repeated nor lost.
     */
    @Test
    fun `a cold open mid-turn shows the text from its first word and goes on without a gap or a repeat`() = wired(authority = true) { h ->
        val controller = openedMidTurn(h)
        // another piece arrives while the ask is on its way: held too, and after the answer's newest seq
        h.transport.frame(piece("rt-1", 101, "p1", 1, 22, " All"))
        runCurrent()
        h.answerLatest("session.events.since", TestFrames.eventsSinceResult("p1", latestSeq = 100, truncated = false, eventsJson = turnEvents(upTo = 100)))
        settle()
        val turn = controller.state.value.turns.last()
        assertEquals(TypedChatTurn("From the Mac", "Let me check.The backups are fine.! All", TypedChatTurn.Status.Sending, turnId = "joined"), turn.copy(tools = emptyList(), timeline = emptyList()))
        assertEquals("the tool, finished, as if the turn had been followed from its start", listOf("tc1"), turn.tools.map { it.id })
        assertTrue(turn.tools.none { it.running })
        assertEquals(listOf(TurnMark(0, toolId = "tc1")), turn.timeline)
        assertEquals(listOf("Hi", "From the Mac"), controller.state.value.turns.map { it.prompt })

        // and the reply goes on from the next piece
        h.transport.frame(piece("rt-1", 102, "p1", 1, 26, " right"))
        settle()
        assertEquals("Let me check.The backups are fine.! All right", controller.state.value.turns.last().reply)
    }

    /** A reasoning piece as Hermes 1.0 stamps it live: the epoch beside the seq, the turn in the payload. */
    private fun thinking(session: String, seq: Long, epoch: String, text: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"reasoning.delta","session_id":"$session","seq":$seq,"replay_epoch":"$epoch",""" +
            """"payload":{"text":"$text","turn_id":"t9"}}}"""

    /**
     * BL-04: a piece held while the catch-up's answer was on its way, and in that answer too, is in the rebuilt turn
     * already: it is not routed a second time with the rest of what was held. A held reply piece was dropped by its
     * stamp all the same, so the fault showed on what no stamp places: a reasoning piece arrived twice, and the
     * reasoning row read doubled.
     */
    @Test
    fun `a reasoning piece held meanwhile and in the catch-up's answer is shown once`() = wired(authority = true) { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        answerRequest(h, 3, stamped(resumedRows(running = true, runningRows, ""","inflight":{"user":"From the Mac","assistant":"","streaming":true}"""), epoch = "p1", last = 98))
        runCurrent()
        // the bot thinks while the join's ask waits: held, and numbered behind the rows
        h.transport.frame(thinking("rt-1", 99, "p1", "The backups"))
        settle()
        answerRequest(h, 2, stamped(deferred(running = true, inflightUser = "From the Mac"), epoch = "p1", last = 99))
        runCurrent()
        // the ring's answer holds the turn's events and that piece too
        val events = turnEvents(upTo = 98).dropLast(1) + "," + params(thinking("rt-1", 99, "p1", "The backups")) + "]"
        h.answerLatest("session.events.since", TestFrames.eventsSinceResult("p1", latestSeq = 99, truncated = false, eventsJson = events))
        settle()
        val turn = controller.state.value.turns.last()
        assertEquals("the reasoning the ring holds, once", TurnReasoning(TurnReasoningCopy.THINKING, "The backups"), turn.reasoning)
        assertEquals("the reply from its first word, as before", "Let me check.The backups are fine", turn.reply)
    }

    /** BL-04: a catch-up the server had to cut says nothing about the turn's start: the rows are shown as before, the first live piece continues from their end, and a hole is left to the rows. */
    @Test
    fun `a cut catch-up leaves the turn to the rows and the next piece`() = wired(authority = true) { h ->
        val controller = openedMidTurn(h)
        h.answerLatest("session.events.since", TestFrames.eventsSinceResult("p1", latestSeq = 99, truncated = true))
        settle()
        // the piece held before the answer (seq 99) lands inside the answer's segment, at the rows' end: placed, as before
        assertEquals(TypedChatTurn("From the Mac", "Let me check..", TypedChatTurn.Status.Sending, turnId = "joined"), controller.state.value.turns.last().copy(tools = emptyList(), timeline = emptyList()))
        // BL-22: the tool is the rows' alone, done, with the output its row keeps: nothing was rebuilt from the events
        assertEquals(listOf("tc1"), controller.state.value.turns.last().tools.map { it.id })
        assertEquals(ToolDetail("Shell", "bash", "shell", "", "ok"), controller.state.value.turns.last().tools.single().detail())
        h.transport.frame(piece("rt-1", 100, "p1", 1, 21, "!"))
        h.transport.frame(piece("rt-1", 102, "p1", 1, 27, " skipped"))
        settle()
        assertEquals("the next piece continues; one that leaves a hole is left to the rows", "Let me check..!", controller.state.value.turns.last().reply)
    }

    // ── BL-03: a restarted backend keeps the stored chat ──────────────────────────────────────────

    /**
     * BL-03: the backend restarted (the gateway's epoch changed). The stored chat survives that on Hermes 1.0: the
     * open chat is re-attached and its rows are read, as after a reconnect, under the runtime id the server gives it now.
     */
    @Test
    fun `a restarted backend re-attaches the open chat and reads its rows`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (_, resyncs) = following(h)
        h.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        runCurrent()
        restored(h)

        h.watermarks.setEpoch("e1")
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(6))
        val wire = h.replaced()
        assertEquals("the open chat is asked for with its rows, once", 1, wire.resumesReadingRows())
        wire.answerLatest("session.resume", resumed(running = false, "user" to "Hi", "assistant" to "Hello").replace("\"rt-1\"", "\"rt-2\""))
        settle()
        assertEquals("attached again under the id the server gives it now", "rt-2", h.sessions.own()?.runtimeSessionId)
        assertEquals(listOf(TypedChatTurn("Hi", "Hello", TypedChatTurn.Status.Complete)), resyncs.last().turns)
        assertFalse(resyncs.last().running)
    }

    // ── review: the bot's own turn over the turn before, joined late ──────────────────────────

    /** The rows of a chat whose bot went on by itself: the turn before, with its reply; the part that runs has no row yet. */
    private val continuationRows = """{"role":"user","text":"Check the backups"},{"role":"assistant","text":"First part."}"""

    /** karga #29: the bot's own turn (a continuation Hermes stamps `auto_continue`) over the turn before. */
    private val continuation = ""","inflight":{"user":"Check the backups","assistant":"","streaming":true,"display_kind":"auto_continue"}"""

    /** The events of the part the bot went on with, from its start: two pieces of segment 0, as the ring holds them. */
    private val newPartEvents =
        listOf(
            """{"type":"message.start","session_id":"rt-1","seq":90,"payload":{"turn_id":"t9"}}""",
            params(piece("rt-1", 91, "p1", 0, 0, "Second ")),
            params(piece("rt-1", 92, "p1", 0, 7, "part.")),
        ).joinToString(",", "[", "]")

    /** The running turn on screen: the turn before, writing again, with the new part streamed onto its reply. */
    private fun continuedTurn(reply: String) = TypedChatTurn("Check the backups", reply, TypedChatTurn.Status.Sending, turnId = "joined")

    /** The chat on screen through a controller, as a launch leaves it: its rows read, nothing running, the follower joined. */
    private suspend fun TestScope.launched(h: Harness): TypedChatController {
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val controller = TypedChatController(h.port, backgroundScope)
        controller.loadHistory()
        settle()
        return controller
    }

    /**
     * The bot's own turn over the turn before (karga #29): the running turn on screen is the turn before, with its
     * reply. A late join rebuilt the turn from its events and blanked that reply: it was gone until the turn ended. The
     * rows keep it, the stream is placed at their end, and the new part's pieces follow onto it, at a join, after a
     * reconnect and on a return alike.
     */
    @Test
    fun `the bot's own turn over the turn before, joined late, keeps that reply and goes on onto it`() = wired(authority = true) { h ->
        val controller = launched(h)
        answerRequest(h, 3, stamped(resumedRows(running = true, continuationRows, continuation), epoch = "p1", last = 92))
        runCurrent()
        answerRequest(h, 2, stamped(deferred(running = true, inflightUser = "Check the backups"), epoch = "p1", last = 92))
        runCurrent()
        assertEquals("the turn's events are asked for", 1, h.frames("session.events.since").size)
        h.answerLatest("session.events.since", TestFrames.eventsSinceResult("p1", latestSeq = 92, truncated = false, eventsJson = newPartEvents))
        settle()
        assertEquals(listOf("Check the backups"), controller.state.value.turns.map { it.prompt })
        assertEquals(continuedTurn("First part.Second part."), controller.state.value.turns.last())
        assertTrue(controller.state.value.busy)

        // and the next piece goes on onto it
        h.transport.frame(piece("rt-1", 93, "p1", 0, 12, " Done"))
        settle()
        assertEquals(continuedTurn("First part.Second part. Done"), controller.state.value.turns.last())
    }

    /** The same after a reconnect: the bot went on by itself while the socket was down, and the re-attach rebuilds the new part. */
    @Test
    fun `the bot's own turn over the turn before, re-attached after a reconnect, keeps that reply`() = wired(authority = true) { h ->
        val controller = launched(h)
        answerRequest(h, 3, resumedRows(running = false, continuationRows))
        answerRequest(h, 2, deferred(running = false))
        settle()
        assertEquals(listOf(TypedChatTurn("Check the backups", "First part.", TypedChatTurn.Status.Complete)), controller.state.value.turns)

        val wire = droppedAndReplaced(h)
        wire.answerReplayOf("rt-1", 81, truncated = false)
        runCurrent()
        // the whole replay brought nothing of the turn (it started on the server after the socket dropped): the screen
        // shows nothing running, the server does, so the transcript is read
        wire.answerLatest("session.resume", stamped(deferred(running = true, inflightUser = "Check the backups"), epoch = "p1", last = 92))
        runCurrent()
        wire.answerLatest("session.resume", stamped(resumedRows(running = true, continuationRows, continuation), epoch = "p1", last = 92))
        runCurrent()
        wire.answerLatest("session.events.since", TestFrames.eventsSinceResult("p1", latestSeq = 92, truncated = false, eventsJson = newPartEvents))
        settle()
        assertEquals(continuedTurn("First part.Second part."), controller.state.value.turns.last())
        assertEquals(listOf("Check the backups"), controller.state.value.turns.map { it.prompt })
    }

    /** The same on a return to the app with the socket up: the bot went on by itself meanwhile. */
    @Test
    fun `the bot's own turn over the turn before, on a return, keeps that reply`() = wired(authority = true) { h ->
        val controller = launched(h)
        answerRequest(h, 3, resumedRows(running = false, continuationRows))
        answerRequest(h, 2, deferred(running = false))
        settle()
        assertFalse(controller.state.value.busy)

        returning(h)
        h.answerLatest("session.resume", deferred(running = true, inflightUser = "Check the backups"))
        runCurrent()
        h.answerLatest("session.resume", stamped(resumedRows(running = true, continuationRows, continuation), epoch = "p1", last = 92))
        runCurrent()
        h.answerLatest("session.events.since", TestFrames.eventsSinceResult("p1", latestSeq = 92, truncated = false, eventsJson = newPartEvents))
        settle()
        assertEquals(continuedTurn("First part.Second part."), controller.state.value.turns.last())
        assertEquals(listOf("Check the backups"), controller.state.value.turns.map { it.prompt })
    }

    // ── review: the rows while a tool runs ──────────────────────────────────────────────────────

    /**
     * Hermes 1.0 while a tool runs: the last row is the assistant's commentary beside its call, and the tool's row is
     * filed only when the call ends.
     */
    private fun commentaryBesideCall(finishReason: String, calls: String) =
        """{"role":"assistant","content":"I will run it.","tool_calls":$calls,"finish_reason":"$finishReason"}"""

    private val callingRow = commentaryBesideCall("tool_calls", """[{"id":"tc1","type":"function","function":{"name":"bash","arguments":"{}"}}]""")

    /**
     * BL-04: a turn whose last row is commentary beside a tool call still running was read as a finished reply, and
     * its prompt was shown twice. The answer's last row says the turn is open (`finish_reason: "tool_calls"`). The
     * rows are the transcript read's, and what they say about the turn is that read's too: a later answer's rows are not
     * taken for them.
     */
    @Test
    fun `a turn whose rows end in commentary beside a tool call still running is shown once`() = wired(authority = true) { h ->
        val controller = launched(h)
        answerRequest(h, 3, stamped(resumedRows(running = true, """{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"},{"role":"user","text":"From the Mac"},$callingRow""", ""","inflight":{"user":"From the Mac","assistant":"","streaming":true}"""), epoch = "p1", last = 95))
        runCurrent()
        // the join's ask, answered with rows of its own (a gateway that leaves them in although asked not to): their
        // last row names no call, and is not the transcript read's
        answerRequest(
            h, 2,
            stamped(resumedRows(running = true, """{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"},{"role":"user","text":"From the Mac"},${commentaryBesideCall("stop", "[]")}""", ""","inflight":{"user":"From the Mac","assistant":"","streaming":true}"""), epoch = "p1", last = 95),
        )
        runCurrent()
        h.answerLatest("session.events.since", TestFrames.eventsSinceResult("p1", latestSeq = 95, truncated = true))
        settle()
        assertEquals("the running turn's row is its own, shown once", listOf("Hi", "From the Mac"), controller.state.value.turns.map { it.prompt })
        assertEquals("with the commentary the rows hold of it", "I will run it.", controller.state.value.turns.last().reply)
        assertTrue(controller.state.value.busy)
    }

    // ── review: a tool's place in a turn joined late ────────────────────────────────────────────

    /** A tool call, started, as Hermes sends it live. */
    private fun toolStart(session: String, seq: Long, toolId: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"tool.start","session_id":"$session","seq":$seq,""" +
            """"payload":{"tool_id":"$toolId","name":"bash","context":"df -h"}}}"""

    /** The same call, ended. */
    private fun toolComplete(session: String, seq: Long, toolId: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"tool.complete","session_id":"$session","seq":$seq,""" +
            """"payload":{"tool_id":"$toolId","name":"bash","duration_s":1.5,"result":"ok"}}}"""

    /** Commentary, a tool, more text: the turn's events from its start, as a turn followed live gets them. */
    private val toolBetweenText = listOf(
        start("rt-1", 80, "t80"),
        delta("rt-1", 81, "t80", 0, "Let me check."),
        interim("rt-1", 82, "t80", 0, "Let me check."),
        toolStart("rt-1", 83, "tc1"),
        toolComplete("rt-1", 84, "tc1"),
        delta("rt-1", 85, "t80", 0, "All good.", segment = 1),
    )

    /** The rows of that turn as Hermes files them by its end: commentary, the tool's row, the answer. */
    private val toolBetweenRows =
        """{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"},{"role":"user","text":"From the Mac"},""" +
            """{"role":"assistant","text":"Let me check."},{"role":"tool","name":"bash","tool_call_id":"tc1","content":"ok"},{"role":"assistant","text":"All good."}"""

    /**
     * BL-04: a turn joined late is rebuilt from its events as one followed from its start: the tool comes at its place
     * in the reply, with its mark, as in a turn followed live (the phone's own here). What the rows hold of the
     * running turn — its reply, its tools and their marks, its reasoning — goes, and the events bring each again.
     */
    @Test
    fun `a turn joined late shows its tool where a turn followed live shows it`() {
        var live: TypedChatTurn? = null
        var joined: TypedChatTurn? = null
        wired { h ->
            val controller = launched(h)
            answerRequest(h, 3, resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
            answerRequest(h, 2, deferred(running = false))
            settle()
            // followed live: the phone's own turn
            controller.edit("From the Mac")
            controller.send()
            runCurrent()
            h.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
            runCurrent()
            toolBetweenText.forEach { h.transport.frame(it) }
            settle()
            live = controller.state.value.turns.last()
            assertEquals("Let me check.All good.", live!!.reply)
        }
        wired(authority = true) { h ->
            val controller = launched(h)
            answerRequest(h, 3, stamped(resumedRows(running = true, toolBetweenRows, ""","inflight":{"user":"From the Mac","assistant":"","streaming":true}"""), epoch = "p1", last = 85))
            runCurrent()
            answerRequest(h, 2, stamped(deferred(running = true, inflightUser = "From the Mac"), epoch = "p1", last = 85))
            runCurrent()
            h.answerLatest("session.events.since", TestFrames.eventsSinceResult("p1", latestSeq = 85, truncated = false, eventsJson = toolBetweenText.joinToString(",", "[", "]") { params(it) }))
            settle()
            joined = controller.state.value.turns.last()
        }
        // BL-11: the turn followed live is the phone's own message, with its identity, the text that went out and the mark
        // of a turn made here; the one joined came from the rows. Only those differ
        assertEquals("the same turn as followed live, tool and mark in place", live?.copy(turnId = null, submission = null, wire = null, sentAs = null, madeHere = false), joined?.copy(turnId = null))
    }

    // ── BL-22: a tool row opens its detail ────────────────────────────────────────────────────────

    /** `tool.start` as Hermes sends it: the call's whole input in `args`, an 80-character `context`. */
    private fun terminalStart(session: String, seq: Long, toolId: String, command: String) =
        event(session, seq, "tool.start", """{"tool_id":"$toolId","name":"terminal","context":"$command","args":{"command":"$command"}}""")

    /** `tool.complete` as Hermes sends it outside verbose mode: the same `args`, the result as a JSON text in `result`, and no `result_text`. */
    private fun terminalComplete(session: String, seq: Long, toolId: String, command: String, output: String, seconds: Double = 1.4): String {
        // the terminal's result as the tool returns it: a JSON text with the output and the exit code; on the wire it is a string of the frame
        val inner = "{\"output\": " + Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(output)) + ", \"exit_code\": 0, \"error\": null}"
        val result = Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(inner))
        return event(session, seq, "tool.complete", """{"tool_id":"$toolId","name":"terminal","duration_s":$seconds,"is_error":false,"context":"$command","args":{"command":"$command"},"result":$result}""")
    }

    /**
     * BL-22: the frames as Hermes sends them end in a row that opens with the call's input and output. Before, the port
     * passed `result_text` alone, which comes only under /verbose, so no row ever opened.
     */
    @Test
    fun `a call as Hermes sends it ends in a row that opens with its input and its output`() = wired { h ->
        val controller = launched(h)
        answerRequest(h, 3, resumed(running = false, "user" to "Hi", "assistant" to "Hello"))
        answerRequest(h, 2, deferred(running = false))
        settle()
        controller.edit("From the Mac")
        controller.send()
        runCurrent()
        h.answerLatest("prompt.submit", """{"status":"streaming","user_row_id":5}""")
        runCurrent()
        h.transport.frame(start("rt-1", 80, "t80"))
        h.transport.frame(terminalStart("rt-1", 81, "tc1", "df -h /var/backups"))
        settle()
        val running = controller.state.value.turns.last().tools.single()
        assertTrue(running.running)
        assertFalse("a running row does not open", running.opensDetail)
        assertEquals("the whole input, from the start", "df -h /var/backups", running.detail?.input)
        h.transport.frame(terminalComplete("rt-1", 82, "tc1", "df -h /var/backups", "Filesystem  Size  Used Avail Use%\n/dev/sdb1   1.8T  1.7T   38G  98%\n"))
        settle()
        val turn = controller.state.value.turns.last()
        assertEquals("one row", listOf("tc1"), turn.tools.map { it.id })
        val done = turn.tools.single()
        assertTrue(done.opensDetail)
        assertEquals(ToolDetail("Shell", "terminal · 1.4 s · exit 0", "shell", "df -h /var/backups", "Filesystem  Size  Used Avail Use%\n/dev/sdb1   1.8T  1.7T   38G  98%"), done.detail)
        assertEquals("at its place, before any word", listOf(TurnMark(0, toolId = "tc1")), turn.timeline)
    }

    /**
     * BL-22: a turn rejoined while it runs, its rows holding a call that ended already (a stored chat's row: the input,
     * and no output, which the transcript keeps for four tools alone). The call's start comes again live under the same
     * id: one row, not two, which the live complete fills in.
     */
    @Test
    fun `a call the rows hold already is one row when its start comes again, and the live complete fills its output in`() = wired { h ->
        val controller = launched(h)
        answerRequest(
            h, 3,
            resumedRows(
                running = true,
                """{"role":"user","text":"Hi"},{"role":"assistant","text":"Hello"},{"role":"user","text":"From the Mac"},{"role":"assistant","text":"Let me check."},""" +
                    """{"role":"tool","name":"terminal","tool_call_id":"tc1","context":"df -h","args":{"command":"df -h"}}""",
                ""","inflight":{"user":"From the Mac","assistant":"Let me check.","streaming":true}""",
            ),
        )
        answerRequest(h, 2, deferred(running = true, inflightUser = "From the Mac", inflightAssistant = "Let me check."))
        settle()
        val turn = controller.state.value.turns.last()
        assertEquals(listOf("tc1"), turn.tools.map { it.id })
        assertEquals("df -h", turn.tools.single().detail()?.input)
        assertNull("the transcript keeps no output of it", turn.tools.single().detail()?.output)
        assertTrue(turn.tools.single().detail()?.storedWithoutOutput == true)
        assertEquals(listOf(TurnMark("Let me check.".length, toolId = "tc1")), turn.timeline)
        // live: the same call starts and ends
        h.transport.frame(terminalStart("rt-1", 93, "tc1", "df -h"))
        h.transport.frame(terminalComplete("rt-1", 94, "tc1", "df -h", "ok\n", seconds = 0.9))
        settle()
        val after = controller.state.value.turns.last()
        assertEquals("one row, not two", listOf("tc1"), after.tools.map { it.id })
        assertEquals(ToolDetail("Shell", "terminal · 0.9 s · exit 0", "shell", "df -h", "ok"), after.tools.single().detail)
        assertEquals("one mark", listOf(TurnMark(13, toolId = "tc1")), after.timeline)
    }

    /**
     * BL-22: the same on the session authority's wire, which sends the raw rows: the call on the assistant row before,
     * the tool's row with the whole result as `content` and its `tool_name`. The reopened turn shows the call with the
     * output its row keeps; the follower's held events bring the same call again under its id, and the live complete
     * fills the detail in: one row.
     */
    @Test
    fun `a resume of a turn that runs with raw rows shows its call with its output, and the live events of the same id make one row`() = wired { h ->
        val controller = launched(h)
        answerRequest(
            h, 3,
            resumedRows(
                running = true,
                """{"role":"user","content":"Hi","row_id":1},{"role":"assistant","content":"Hello","row_id":2},{"role":"user","content":"From the Mac","row_id":3},""" +
                    """{"role":"assistant","content":"Let me check.","row_id":4},""" +
                    """{"role":"assistant","content":"","row_id":5,"tool_calls":[{"id":"tc1","type":"function","function":{"name":"terminal","arguments":"{\"command\":\"df -h\"}"}}]},""" +
                    """{"role":"tool","content":"{\"output\": \"ok\\n\", \"exit_code\": 0, \"error\": null}","tool_call_id":"tc1","tool_name":"terminal","row_id":6}""",
                ""","inflight":{"user":"From the Mac","assistant":"Let me check.","streaming":true}""",
            ),
        )
        answerRequest(h, 2, deferred(running = true, inflightUser = "From the Mac", inflightAssistant = "Let me check."))
        settle()
        val turn = controller.state.value.turns.last()
        assertEquals(listOf("tc1"), turn.tools.map { it.id })
        assertEquals("the output the row keeps, read as a terminal's result", ToolDetail("Shell", "terminal · exit 0", "shell", "df -h", "ok"), turn.tools.single().detail())
        assertEquals(listOf(TurnMark("Let me check.".length, toolId = "tc1")), turn.timeline)
        // live: the same call starts and ends under its id
        h.transport.frame(terminalStart("rt-1", 93, "tc1", "df -h"))
        h.transport.frame(terminalComplete("rt-1", 94, "tc1", "df -h", "ok\n", seconds = 0.9))
        settle()
        val after = controller.state.value.turns.last()
        assertEquals("one row, not two", listOf("tc1"), after.tools.map { it.id })
        assertEquals(ToolDetail("Shell", "terminal · 0.9 s · exit 0", "shell", "df -h", "ok"), after.tools.single().detail)
        assertEquals("one mark", listOf(TurnMark(13, toolId = "tc1")), after.timeline)
    }
}
