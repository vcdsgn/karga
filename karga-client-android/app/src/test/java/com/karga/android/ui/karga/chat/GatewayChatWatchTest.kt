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
import com.karga.android.ui.chat.ChatResync
import com.karga.android.ui.chat.TypedChatTurn
import com.karga.android.ui.chat.TypedChatUpdate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Turns of the open chat that this phone did not start, through the real client over a scripted socket (M2.0): a turn
 * the phone joins is shown from the server's rows and followed from there; one another device starts later is shown
 * when it starts, with the phone's own queued prompt kept out of it; the phone's own turn, acknowledged as streaming,
 * is never asked about.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GatewayChatWatchTest {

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
        val h = Harness(this)
        h.start()
        try {
            body(h)
        } finally {
            h.client.stop()
            runCurrent()
        }
    }

    private fun start(session: String, seq: Long, turn: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"$session","seq":$seq,"payload":{"turn_id":"$turn"}}}"""

    private fun delta(session: String, seq: Long, turn: String, offset: Int, text: String) =
        """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"$session","seq":$seq,""" +
            """"payload":{"offset":$offset,"segment":"text","text":"$text","turn_id":"$turn"}}}"""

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
        backgroundScope.launch { h.port.watch().collect { println("DBG collector got $it on ${Thread.currentThread().name}"); watched += it } }
        backgroundScope.launch { h.port.resyncs.collect { resyncs += it } }
        runCurrent()
        return watched to resyncs
    }

    @Test
    fun `joining a chat whose turn runs shows it from the server's rows and follows it`() = wired { h ->
        h.sessions.save(SessionStore.OwnSession(storedSessionId = "stored-1", runtimeSessionId = "rt-1"))
        val (watched, resyncs) = following(h)
        assertEquals("the chat is resumed to see what runs there", 1, h.frames("session.resume").size)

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
        h.transport.frame(delta("rt-1", 11, "t9", 2, "older than the rows"))
        h.transport.frame(complete("rt-1", 12))
        settle()
        println("DBG assert now watched=$watched")
        repeat(3) { runCurrent(); println("DBG after extra pass $it watched=$watched") }
        advanceUntilIdle()
        println("DBG after advanceUntilIdle watched=$watched")
        assertEquals(
            listOf(
                TypedChatUpdate.TurnStarted("joined", "From the Mac", "Look", own = false),
                // the server's offsets travel with the text: the screen drops what its rows already hold (TypedChat)
                TypedChatUpdate.Delta("ing", 4),
                TypedChatUpdate.Delta("older than the rows", 2),
                TypedChatUpdate.Complete,
            ),
            watched,
        )
        // the turn ended: the server's rows are the truth about what it said
        assertEquals("read once more", 2, h.frames("session.resume").size)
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
        h.transport.frame(delta("rt-1", 21, "t7", 0, "Working"))
        settle()
        assertEquals("whose turn it is, is asked of the server", 2, h.frames("session.resume").size)
        assertTrue("nothing is shown before the answer", watched.isEmpty())
        h.answerLatest(
            "session.resume",
            resumed(running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", inflightUser = "From the Mac"),
        )
        runCurrent()
        assertEquals(
            listOf(TypedChatUpdate.TurnStarted("t7", "From the Mac", "", own = false), TypedChatUpdate.Delta("Working", 0)),
            watched,
        )
        val shown = resyncs.last()
        assertTrue(shown.running)
        assertEquals(TypedChatTurn("From the Mac", "", TypedChatTurn.Status.Sending, turnId = "t7"), shown.turns?.last())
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
                inflightUser = "From the Mac", queued = "Phone prompt",
            ),
        )
        runCurrent()
        assertEquals(
            listOf(TypedChatUpdate.TurnStarted("t3", "From the Mac", "", own = false), TypedChatUpdate.Delta("The Mac's reply", 0)),
            watched,
        )
        assertTrue("the phone's own turn has none of it", own.isEmpty())
        h.transport.frame(complete("rt-1", 32))
        settle()
        assertEquals(TypedChatUpdate.Complete, watched.last())
        assertTrue("and no end either: that turn was not the phone's", own.isEmpty())

        // then the phone's turn starts: the server runs the phone's prompt now
        h.transport.frame(start("rt-1", 33, "t4"))
        settle()
        h.answerLatest(
            "session.resume",
            resumed(
                running = true, "user" to "Hi", "assistant" to "Hello", "user" to "From the Mac", "assistant" to "Mac reply", "user" to "Phone prompt",
                inflightUser = "Phone prompt",
            ),
        )
        runCurrent()
        assertEquals(listOf(TypedChatUpdate.TurnStarted("t4", "Phone prompt", "", own = true)), own)
        h.transport.frame(delta("rt-1", 34, "t4", 0, "The phone's reply"))
        h.transport.frame(complete("rt-1", 35))
        settle()
        assertEquals(TypedChatUpdate.Delta("The phone's reply"), own[1])
        assertEquals(TypedChatUpdate.Complete, own[2])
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
}
